package launcher.core

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.concurrent.thread

/**
 * Pure Kotlin PE32+ (x64) import table injector for PreLoad.NET.dll (DllMain).
 * Mirrors BedrockBoot's PeNet AddImport("PreLoad.NET.dll", "DllMain") behavior without external PE dependencies.
 */
object PeImportInjector {

    private const val IMAGE_SCN_CNT_INITIALIZED_DATA = 0x00000040
    private const val IMAGE_SCN_MEM_READ = 0x40000000
    private const val IMAGE_SCN_MEM_WRITE = 0x80000000.toInt()
    private const val SECTION_CHAR_RW_DATA =
        IMAGE_SCN_CNT_INITIALIZED_DATA or IMAGE_SCN_MEM_READ or IMAGE_SCN_MEM_WRITE

    fun hasImport(exeFile: File, dllName: String = "PreLoad.NET.dll"): Boolean {
        if (!exeFile.exists() || exeFile.length() < 512L) return false
        return runCatching {
            val bytes = exeFile.readBytes()
            val layout = parsePeLayout(bytes) ?: return false
            findImportNames(bytes, layout).any { it.equals(dllName, ignoreCase = true) }
        }.getOrDefault(false)
    }

    fun injectImport(exeFile: File, dllName: String = "PreLoad.NET.dll", exportName: String = "DllMain") {
        val raw = exeFile.readBytes()
        val layout = parsePeLayout(raw) ?: throw IOException("不支持的 PE 文件格式 (仅支持 x64 PE32+): ${exeFile.name}")
        if (findImportNames(raw, layout).any { it.equals(dllName, ignoreCase = true) }) {
            return // already imported
        }

        // Collect existing 20-byte IMAGE_IMPORT_DESCRIPTOR entries (excluding null terminator)
        val existingDescs = ByteArrayOutputStream()
        var existingCount = 0
        if (layout.importDirRva != 0 && layout.importDirSize >= 20) {
            var off = rvaToFileOffset(layout.sections, layout.importDirRva)
                ?: throw IOException("无法定位 PE 导入表 RVA=0x${layout.importDirRva.toString(16)}")
            while (off + 20 <= raw.size) {
                val origFirstThunk = readU32(raw, off)
                val nameRva = readU32(raw, off + 12)
                val firstThunk = readU32(raw, off + 16)
                if (origFirstThunk == 0 && nameRva == 0 && firstThunk == 0) break
                existingDescs.write(raw, off, 20)
                existingCount++
                off += 20
            }
        }

        val firstSectionRaw = layout.sections.filter { it.sizeOfRawData > 0 }.minOfOrNull { it.pointerToRawData }
            ?: throw IOException("PE 文件不包含有效节区")
        val newSecHdrOffset = layout.sectionTableOffset + layout.numberOfSections * 40
        if (newSecHdrOffset + 40 > firstSectionRaw) {
            throw IOException("PE 头部空间不足，无法添加导入表节区")
        }

        val lastRawEnd = layout.sections.maxOf { it.pointerToRawData + it.sizeOfRawData }.coerceAtLeast(raw.size)
        val newSectionRaw = alignUp(lastRawEnd, layout.fileAlignment)
        val maxSectionEndRva = layout.sections.maxOf {
            it.virtualAddress + maxOf(it.virtualSize, it.sizeOfRawData)
        }.coerceAtLeast(layout.sizeOfImage)
        val newSectionRva = alignUp(maxSectionEndRva, layout.sectionAlignment)

        // Build new .md3limp section content:
        // [existing descriptors (existingCount * 20)] + [new descriptor (20)] + [null descriptor (20)]
        // + pad to 8 bytes + [ILT (16 bytes)] + [IAT (16 bytes)] + [Hint/Name] + [DLL Name]
        val descTableBytes = (existingCount + 2) * 20
        val tablesStart = alignUp(descTableBytes, 8)
        val iltOffset = tablesStart
        val iatOffset = iltOffset + 16
        val hintNameOffset = iatOffset + 16
        val exportBytes = exportName.toByteArray(Charsets.US_ASCII)
        val dllBytes = dllName.toByteArray(Charsets.US_ASCII)
        val hintEntryLen = 2 + exportBytes.size + 1
        val dllNameOffset = alignUp(hintNameOffset + hintEntryLen, 2)
        val virtualSize = dllNameOffset + dllBytes.size + 1
        val rawSize = alignUp(virtualSize, layout.fileAlignment)

        val secData = ByteArray(rawSize)
        val existingArr = existingDescs.toByteArray()
        System.arraycopy(existingArr, 0, secData, 0, existingArr.size)

        val newDescOffset = existingCount * 20
        val iltRva = newSectionRva + iltOffset
        val iatRva = newSectionRva + iatOffset
        val hintNameRva = newSectionRva + hintNameOffset
        val dllNameRva = newSectionRva + dllNameOffset

        writeU32(secData, newDescOffset, iltRva)
        writeU32(secData, newDescOffset + 4, 0)
        writeU32(secData, newDescOffset + 8, 0)
        writeU32(secData, newDescOffset + 12, dllNameRva)
        writeU32(secData, newDescOffset + 16, iatRva)
        // Null terminator (20 zero bytes) follows automatically since array is zero-initialized.

        writeU64(secData, iltOffset, hintNameRva.toLong() and 0xFFFFFFFFL)
        writeU64(secData, iatOffset, hintNameRva.toLong() and 0xFFFFFFFFL)
        writeU16(secData, hintNameOffset, 0)
        System.arraycopy(exportBytes, 0, secData, hintNameOffset + 2, exportBytes.size)
        System.arraycopy(dllBytes, 0, secData, dllNameOffset, dllBytes.size)

        // Assemble output binary
        val out = ByteArray(newSectionRaw + rawSize)
        System.arraycopy(raw, 0, out, 0, minOf(raw.size, newSectionRaw))
        System.arraycopy(secData, 0, out, newSectionRaw, rawSize)

        // Update COFF + Optional Header fields
        writeU16(out, layout.coffOffset + 2, layout.numberOfSections + 1)
        val updatedSizeOfImage = alignUp(newSectionRva + virtualSize, layout.sectionAlignment)
        writeU32(out, layout.optOffset + 56, updatedSizeOfImage)
        val neededHdrSize = alignUp(newSecHdrOffset + 40, layout.fileAlignment).coerceAtMost(firstSectionRaw)
        if (layout.sizeOfHeaders < neededHdrSize) {
            writeU32(out, layout.optOffset + 60, neededHdrSize)
        }
        // Clear CheckSum
        writeU32(out, layout.optOffset + 64, 0)
        // Update DataDirectory[1] (Import)
        writeU32(out, layout.dataDirOffset + 8, newSectionRva)
        writeU32(out, layout.dataDirOffset + 12, (existingCount + 1) * 20)
        // Clear DataDirectory[4] (Certificate Table) because modifying EXE invalidates Authenticode signature
        if (layout.numberOfRvaAndSizes > 4) {
            writeU32(out, layout.dataDirOffset + 4 * 8, 0)
            writeU32(out, layout.dataDirOffset + 4 * 8 + 4, 0)
        }
        // Clear DataDirectory[11] (Bound Import) so Windows loader binds all descriptors cleanly
        if (layout.numberOfRvaAndSizes > 11) {
            writeU32(out, layout.dataDirOffset + 11 * 8, 0)
            writeU32(out, layout.dataDirOffset + 11 * 8 + 4, 0)
        }

        // Write new section header (40 bytes)
        val secName = ".md3limp".toByteArray(Charsets.US_ASCII)
        for (i in 0 until 8) {
            out[newSecHdrOffset + i] = if (i < secName.size) secName[i] else 0
        }
        writeU32(out, newSecHdrOffset + 8, virtualSize)
        writeU32(out, newSecHdrOffset + 12, newSectionRva)
        writeU32(out, newSecHdrOffset + 16, rawSize)
        writeU32(out, newSecHdrOffset + 20, newSectionRaw)
        writeU32(out, newSecHdrOffset + 24, 0)
        writeU32(out, newSecHdrOffset + 28, 0)
        writeU16(out, newSecHdrOffset + 32, 0)
        writeU16(out, newSecHdrOffset + 34, 0)
        writeU32(out, newSecHdrOffset + 36, SECTION_CHAR_RW_DATA)

        val tmpFile = File(exeFile.parentFile, "${exeFile.name}.md3ltmp")
        tmpFile.writeBytes(out)
        Files.move(tmpFile.toPath(), exeFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private data class PeSection(
        val virtualSize: Int,
        val virtualAddress: Int,
        val sizeOfRawData: Int,
        val pointerToRawData: Int,
    )

    private data class PeLayout(
        val coffOffset: Int,
        val numberOfSections: Int,
        val optOffset: Int,
        val sectionAlignment: Int,
        val fileAlignment: Int,
        val sizeOfImage: Int,
        val sizeOfHeaders: Int,
        val numberOfRvaAndSizes: Int,
        val dataDirOffset: Int,
        val importDirRva: Int,
        val importDirSize: Int,
        val sectionTableOffset: Int,
        val sections: List<PeSection>,
    )

    private fun parsePeLayout(bytes: ByteArray): PeLayout? {
        if (bytes.size < 256 || bytes[0] != 'M'.code.toByte() || bytes[1] != 'Z'.code.toByte()) return null
        val peOffset = readU32(bytes, 0x3C)
        if (peOffset <= 0 || peOffset + 24 >= bytes.size) return null
        if (bytes[peOffset] != 'P'.code.toByte() || bytes[peOffset + 1] != 'E'.code.toByte() ||
            bytes[peOffset + 2] != 0.toByte() || bytes[peOffset + 3] != 0.toByte()
        ) return null

        val coffOffset = peOffset + 4
        val numberOfSections = readU16(bytes, coffOffset + 2)
        val sizeOfOptionalHeader = readU16(bytes, coffOffset + 16)
        val optOffset = coffOffset + 20
        val magic = readU16(bytes, optOffset)
        if (magic != 0x020B) return null // PE32+ only

        val sectionAlignment = readU32(bytes, optOffset + 32)
        val fileAlignment = readU32(bytes, optOffset + 36)
        val sizeOfImage = readU32(bytes, optOffset + 56)
        val sizeOfHeaders = readU32(bytes, optOffset + 60)
        val numberOfRvaAndSizes = readU32(bytes, optOffset + 108)
        if (numberOfRvaAndSizes < 2) return null

        val dataDirOffset = optOffset + 112
        val importDirRva = readU32(bytes, dataDirOffset + 8)
        val importDirSize = readU32(bytes, dataDirOffset + 12)
        val sectionTableOffset = optOffset + sizeOfOptionalHeader
        if (sectionTableOffset + numberOfSections * 40 > bytes.size) return null

        val sections = (0 until numberOfSections).map { idx ->
            val s = sectionTableOffset + idx * 40
            PeSection(
                virtualSize = readU32(bytes, s + 8),
                virtualAddress = readU32(bytes, s + 12),
                sizeOfRawData = readU32(bytes, s + 16),
                pointerToRawData = readU32(bytes, s + 20),
            )
        }

        return PeLayout(
            coffOffset = coffOffset,
            numberOfSections = numberOfSections,
            optOffset = optOffset,
            sectionAlignment = sectionAlignment,
            fileAlignment = fileAlignment,
            sizeOfImage = sizeOfImage,
            sizeOfHeaders = sizeOfHeaders,
            numberOfRvaAndSizes = numberOfRvaAndSizes,
            dataDirOffset = dataDirOffset,
            importDirRva = importDirRva,
            importDirSize = importDirSize,
            sectionTableOffset = sectionTableOffset,
            sections = sections,
        )
    }

    private fun findImportNames(bytes: ByteArray, layout: PeLayout): List<String> {
        if (layout.importDirRva == 0) return emptyList()
        var off = rvaToFileOffset(layout.sections, layout.importDirRva) ?: return emptyList()
        val names = mutableListOf<String>()
        while (off + 20 <= bytes.size) {
            val origFirstThunk = readU32(bytes, off)
            val nameRva = readU32(bytes, off + 12)
            val firstThunk = readU32(bytes, off + 16)
            if (origFirstThunk == 0 && nameRva == 0 && firstThunk == 0) break
            val nameOff = rvaToFileOffset(layout.sections, nameRva)
            if (nameOff != null) {
                var end = nameOff
                while (end < bytes.size && bytes[end] != 0.toByte()) end++
                names += String(bytes, nameOff, end - nameOff, Charsets.US_ASCII)
            }
            off += 20
        }
        return names
    }

    private fun rvaToFileOffset(sections: List<PeSection>, rva: Int): Int? {
        val target = rva.toLong() and 0xFFFFFFFFL
        for (sec in sections) {
            val va = sec.virtualAddress.toLong() and 0xFFFFFFFFL
            val span = maxOf(sec.virtualSize.toLong() and 0xFFFFFFFFL, sec.sizeOfRawData.toLong() and 0xFFFFFFFFL)
            if (target >= va && target < va + span) {
                return (sec.pointerToRawData + (target - va)).toInt()
            }
        }
        return null
    }

    private fun alignUp(value: Int, alignment: Int): Int {
        if (alignment <= 1) return value
        val rem = value % alignment
        return if (rem == 0) value else value + (alignment - rem)
    }

    private fun readU16(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun readU32(b: ByteArray, o: Int): Int =
        ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int

    private fun writeU16(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xFF).toByte()
        b[o + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun writeU32(b: ByteArray, o: Int, v: Int) {
        ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(v)
    }

    private fun writeU64(b: ByteArray, o: Int, v: Long) {
        ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(v)
    }
}

/**
 * Manages PreLoad.NET.dll component in MD3L's data directory (LauncherDirs.dataDir/preload/).
 */
object PreLoadDllStore {

    private const val VERSION_URL = "https://raw.githubusercontent.com/Round-Studio/PreLoad.NET-Release/main/version"
    private const val CNB_URL_TEMPLATE = "https://cnb.cool/RoundStudio_cnb/preload.net-build/-/releases/download/v%s/PreLoad.NET.dll"
    private const val GH_URL_TEMPLATE = "https://github.com/Round-Studio/PreLoad.NET-Release/releases/download/v%s/PreLoad.NET.dll"
    private const val GH_LATEST_FALLBACK = "https://github.com/Round-Studio/PreLoad.NET-Release/releases/latest/download/PreLoad.NET.dll"
    private const val CNB_LATEST_FALLBACK = "https://cnb.cool/RoundStudio_cnb/preload.net-build/-/releases/latest/download/PreLoad.NET.dll"

    fun storeDir(): File = File(LauncherDirs.dataDir, "preload").also { it.mkdirs() }

    fun dllFile(): File = File(storeDir(), "PreLoad.NET.dll")

    fun versionFile(): File = File(storeDir(), "version.txt")

    fun hasLocalDll(): Boolean {
        val f = dllFile()
        return f.exists() && f.length() >= 512 * 1024L
    }

    fun localVersion(): String? = runCatching {
        versionFile().takeIf { it.exists() }?.readText(Charsets.UTF_8)?.trim()?.takeIf { it.isNotBlank() }
    }.getOrNull()

    suspend fun ensureLatestDll(forceUpdate: Boolean = false): File = withContext(Dispatchers.IO) {
        val local = dllFile()
        if (!forceUpdate && hasLocalDll()) {
            return@withContext local
        }

        val remoteVersion = runCatching {
            GithubMirrorDownloader.fetchText(VERSION_URL, timeoutSec = 10).trim()
        }.getOrNull()?.takeIf { it.isNotBlank() && it.length < 40 }

        val candidateUrls = buildList {
            if (!remoteVersion.isNullOrBlank()) {
                add(String.format(CNB_URL_TEMPLATE, remoteVersion))
                addAll(GithubMirrorDownloader.buildCandidateUrls(String.format(GH_URL_TEMPLATE, remoteVersion)))
            }
            add(CNB_LATEST_FALLBACK)
            addAll(GithubMirrorDownloader.buildCandidateUrls(GH_LATEST_FALLBACK))
        }.distinct()

        val tmp = File(storeDir(), "PreLoad.NET.dll.tmp")
        var lastError: Throwable? = null
        for (url in candidateUrls) {
            try {
                BedrockAdaptiveDownloader.download(url, tmp)
                if (tmp.length() >= 512 * 1024L && isPeBinary(tmp)) {
                    Files.move(tmp.toPath(), local.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    if (!remoteVersion.isNullOrBlank()) {
                        runCatching { versionFile().writeText(remoteVersion, Charsets.UTF_8) }
                    }
                    println("[MD3L-PreLoad] PreLoad.NET.dll 更新成功 (${local.length()} bytes)")
                    return@withContext local
                }
                tmp.delete()
            } catch (e: Throwable) {
                lastError = e
                tmp.delete()
            }
        }
        if (hasLocalDll()) return@withContext local
        throw lastError ?: IOException("PreLoad.NET.dll 下载失败")
    }

    private fun isPeBinary(file: File): Boolean {
        if (!file.exists() || file.length() < 64L) return false
        val hdr = ByteArray(2)
        file.inputStream().use { it.read(hdr) }
        return hdr[0] == 'M'.code.toByte() && hdr[1] == 'Z'.code.toByte()
    }
}

/**
 * Bedrock DLL Mod index, GitHub release resolver, local manager & Windows delayed injector.
 * Storage layout is strictly MD3L: <versionDir>/config/md3l/mods.json and <versionDir>/config/md3l/mods/.
 */
object BedrockDllModManager {

    private const val INDEX_URL = "https://pkg.roundstudio.top/index.json"
    private const val CACHE_TTL_MS = 30 * 60 * 1000L

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    @Serializable
    data class RemoteDllMod(
        val id: String = "",
        val name: String = "",
        val description: String = "",
        val author: String = "",
        val repo: String = "",
        val icon: String = "",
        val versionCompatibility: List<String> = emptyList(),
        val dependencies: List<String> = emptyList(),
        val tags: List<String> = emptyList(),
    )

    data class ReleaseAsset(
        val name: String,
        val downloadUrl: String,
        val size: Long = -1L,
    )

    data class GithubReleaseInfo(
        val tagName: String,
        val name: String,
        val body: String = "",
        val publishedAt: String = "",
        val assets: List<ReleaseAsset> = emptyList(),
    )

    @Serializable
    data class InstalledDllMod(
        val fileName: String,
        val displayName: String = fileName.removeSuffix(".dll"),
        val isPreLoad: Boolean = false,
        val isEnable: Boolean = true,
        val injectDelay: Int = 20_000,
        val sourceId: String = "",
        val versionTag: String = "",
        val repo: String = "",
    )

    data class LaunchInjectionPlan(
        val usedPreLoadNet: Boolean,
        val delayedInjectTargets: List<Pair<File, Int>>,
    )

    private fun indexCacheFile(): File {
        val dir = File(LauncherDirs.dataDir, "cache")
        dir.mkdirs()
        return File(dir, "dll_mods_index.json")
    }

    fun md3lConfigDir(versionDir: File): File = File(versionDir, "config/md3l").also { it.mkdirs() }

    fun modsDir(versionDir: File): File = File(md3lConfigDir(versionDir), "mods").also { it.mkdirs() }

    fun modsJsonFile(versionDir: File): File = File(md3lConfigDir(versionDir), "mods.json")

    fun backupRowDir(versionDir: File): File = File(md3lConfigDir(versionDir), "row").also { it.mkdirs() }

    suspend fun fetchRemoteIndex(forceRefresh: Boolean = false): List<RemoteDllMod> = withContext(Dispatchers.IO) {
        val cache = indexCacheFile()
        if (!forceRefresh && cache.exists() && cache.length() > 10 &&
            System.currentTimeMillis() - cache.lastModified() < CACHE_TTL_MS
        ) {
            val cached = runCatching { parseIndexJson(cache.readText(Charsets.UTF_8)) }.getOrNull()
            if (!cached.isNullOrEmpty()) return@withContext cached
        }

        val body = runCatching { BedrockAdaptiveDownloader.fetchText(INDEX_URL, timeoutSec = 15) }.getOrNull()
        if (!body.isNullOrBlank()) {
            val parsed = runCatching { parseIndexJson(body) }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) {
                runCatching { cache.writeText(body, Charsets.UTF_8) }
                return@withContext parsed
            }
        }

        if (cache.exists() && cache.length() > 10) {
            return@withContext runCatching { parseIndexJson(cache.readText(Charsets.UTF_8)) }.getOrDefault(emptyList())
        }
        emptyList()
    }

    private fun parseIndexJson(raw: String): List<RemoteDllMod> {
        val elem = json.parseToJsonElement(raw)
        val arr: JsonArray = when (elem) {
            is JsonArray -> elem
            is JsonObject -> elem["mods"]?.jsonArray ?: elem["packages"]?.jsonArray ?: elem["items"]?.jsonArray ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            fun str(vararg keys: String): String =
                keys.firstNotNullOfOrNull { k -> obj[k]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } } ?: ""
            fun strList(vararg keys: String): List<String> {
                val k = keys.firstOrNull { it in obj } ?: return emptyList()
                return (obj[k] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
            }
            val name = str("name", "Name", "title")
            val id = str("id", "Id").ifBlank { name }
            if (name.isBlank() && id.isBlank()) return@mapNotNull null
            RemoteDllMod(
                id = id,
                name = name.ifBlank { id },
                description = str("description", "Description", "desc"),
                author = str("author", "Author"),
                repo = str("repo", "Repo", "github", "url"),
                icon = str("icon", "Icon", "avatar"),
                versionCompatibility = strList("version_compatibility", "versionCompatibility", "versions", "mcVersions"),
                dependencies = strList("dependencies", "Dependencies"),
                tags = strList("tags", "Tags"),
            )
        }
    }

    suspend fun fetchGithubReleases(repo: String): List<GithubReleaseInfo> = withContext(Dispatchers.IO) {
        val normalized = normalizeOwnerRepo(repo) ?: throw IOException("无效的 GitHub 仓库地址: $repo")
        val apiUrl = "https://api.github.com/repos/$normalized/releases"
        val text = GithubMirrorDownloader.fetchText(apiUrl, timeoutSec = 15)
        val arr = json.parseToJsonElement(text).jsonArray
        arr.mapNotNull { elem ->
            val obj = elem.jsonObject
            val tag = obj["tag_name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: tag
            val body = obj["body"]?.jsonPrimitive?.contentOrNull ?: ""
            val pub = obj["published_at"]?.jsonPrimitive?.contentOrNull ?: ""
            val assets = obj["assets"]?.jsonArray?.mapNotNull assetItem@{ aElem ->
                val a = aElem.jsonObject
                val aName = a["name"]?.jsonPrimitive?.contentOrNull ?: return@assetItem null
                val url = a["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return@assetItem null
                val size = a["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: -1L
                ReleaseAsset(name = aName, downloadUrl = url, size = size)
            } ?: emptyList()
            GithubReleaseInfo(tagName = tag, name = name, body = body, publishedAt = pub, assets = assets)
        }
    }

    private fun normalizeOwnerRepo(repo: String): String? {
        val trimmed = repo.trim().removeSuffix("/")
        val clean = if ("github.com/" in trimmed) {
            trimmed.substringAfter("github.com/").removeSuffix(".git")
        } else trimmed
        val parts = clean.split("/").filter { it.isNotBlank() }
        return if (parts.size >= 2) "${parts[0]}/${parts[1]}" else null
    }

    fun listInstalledMods(versionDir: File): List<InstalledDllMod> {
        val modsFolder = modsDir(versionDir)
        val cfgFile = modsJsonFile(versionDir)
        val existing = if (cfgFile.exists()) {
            runCatching { json.decodeFromString<List<InstalledDllMod>>(cfgFile.readText(Charsets.UTF_8)) }
                .getOrDefault(emptyList())
        } else emptyList()

        val diskFiles = modsFolder.listFiles { f -> f.isFile && f.extension.equals("dll", ignoreCase = true) }
            ?: emptyArray()

        val synced = mutableListOf<InstalledDllMod>()
        val diskNames = diskFiles.map { it.name.lowercase() }.toSet()
        for (mod in existing) {
            if (mod.fileName.lowercase() in diskNames) {
                synced += mod
            }
        }
        for (file in diskFiles) {
            if (file.name.lowercase() !in existing.map { it.fileName.lowercase() }) {
                synced += InstalledDllMod(
                    fileName = file.name,
                    displayName = file.nameWithoutExtension,
                    isPreLoad = file.name.equals("native.dll", ignoreCase = true),
                    isEnable = true,
                    injectDelay = 20_000,
                )
            }
        }
        if (synced != existing) {
            saveInstalledMods(versionDir, synced)
        }
        return synced
    }

    fun saveInstalledMods(versionDir: File, mods: List<InstalledDllMod>) {
        val cfgFile = modsJsonFile(versionDir)
        cfgFile.parentFile?.mkdirs()
        cfgFile.writeText(json.encodeToString(mods), Charsets.UTF_8)
    }

    suspend fun installRemoteDllAsset(
        versionDir: File,
        asset: ReleaseAsset,
        mod: RemoteDllMod,
        versionTag: String,
        injectDelay: Int = 20_000,
        onProgress: ((Float, String) -> Unit)? = null,
    ): InstalledDllMod = withContext(Dispatchers.IO) {
        val targetDir = modsDir(versionDir)
        val targetFile = File(targetDir, asset.name)
        onProgress?.invoke(0.1f, "正在下载 ${asset.name}...")
        GithubMirrorDownloader.downloadFile(
            rawUrl = asset.downloadUrl,
            destFile = targetFile,
            expectedMagic = "MZ",
        ) { prog ->
            val frac = if (prog.totalBytes > 0) (prog.downloadedBytes.toFloat() / prog.totalBytes).coerceIn(0.1f, 0.95f) else 0.5f
            onProgress?.invoke(frac, "下载中 ${prog.downloadedBytes / 1024} KB...")
        }

        val isPreLoad = asset.name.equals("native.dll", ignoreCase = true)
        val entry = InstalledDllMod(
            fileName = asset.name,
            displayName = mod.name.ifBlank { asset.name.removeSuffix(".dll") },
            isPreLoad = isPreLoad,
            isEnable = true,
            injectDelay = injectDelay,
            sourceId = mod.id,
            versionTag = versionTag,
            repo = mod.repo,
        )
        upsertMod(versionDir, entry)
        onProgress?.invoke(1f, "DLL 模组安装完成")
        entry
    }

    fun importLocalDll(
        versionDir: File,
        sourceFile: File,
        isPreLoad: Boolean = sourceFile.name.equals("native.dll", ignoreCase = true),
        injectDelay: Int = 20_000,
    ): InstalledDllMod {
        require(sourceFile.exists() && sourceFile.isFile) { "DLL 文件不存在: ${sourceFile.absolutePath}" }
        val dest = File(modsDir(versionDir), sourceFile.name)
        sourceFile.copyTo(dest, overwrite = true)
        val entry = InstalledDllMod(
            fileName = dest.name,
            displayName = dest.nameWithoutExtension,
            isPreLoad = isPreLoad,
            isEnable = true,
            injectDelay = injectDelay,
        )
        upsertMod(versionDir, entry)
        return entry
    }

    private fun upsertMod(versionDir: File, mod: InstalledDllMod) {
        val current = listInstalledMods(versionDir).toMutableList()
        val idx = current.indexOfFirst { it.fileName.equals(mod.fileName, ignoreCase = true) }
        if (idx >= 0) current[idx] = mod else current += mod
        saveInstalledMods(versionDir, current)
    }

    fun setModEnabled(versionDir: File, fileName: String, enabled: Boolean) {
        val updated = listInstalledMods(versionDir).map {
            if (it.fileName.equals(fileName, ignoreCase = true)) it.copy(isEnable = enabled) else it
        }
        saveInstalledMods(versionDir, updated)
    }

    fun updateModMode(versionDir: File, fileName: String, isPreLoad: Boolean, injectDelay: Int) {
        val updated = listInstalledMods(versionDir).map {
            if (it.fileName.equals(fileName, ignoreCase = true)) {
                it.copy(isPreLoad = isPreLoad, injectDelay = injectDelay.coerceIn(0, 120_000))
            } else it
        }
        saveInstalledMods(versionDir, updated)
    }

    fun removeMod(versionDir: File, fileName: String) {
        val remaining = listInstalledMods(versionDir).filterNot { it.fileName.equals(fileName, ignoreCase = true) }
        saveInstalledMods(versionDir, remaining)
        File(modsDir(versionDir), fileName).delete()
    }

    /**
     * Prepares PreLoad.NET.dll, PE import patching, <versionDir>/preload/, and LeviLamina files prior to launch.
     */
    suspend fun prepareForLaunch(
        versionDir: File,
        bodyFile: String = "Minecraft.Windows.exe",
    ): LaunchInjectionPlan = withContext(Dispatchers.IO) {
        val exeFile = File(versionDir, bodyFile)
        val rowBackup = File(backupRowDir(versionDir), File(bodyFile).name)
        val preloadDir = File(versionDir, "preload").also { it.mkdirs() }

        // Also restore or guard bundled vcruntime140_1.dll when using LeviLamina/PreLoad (prevents CRT mismatch crashes)
        val vcRuntimeFile = File(versionDir, "vcruntime140_1.dll")
        val vcRuntimeBackup = File(backupRowDir(versionDir), "vcruntime140_1.dll.bak")

        // Always keep an untouched backup of Minecraft.Windows.exe under <versionDir>/config/md3l/row/
        if (!rowBackup.exists() && exeFile.exists()) {
            // If exe wasn't already patched by MD3L, save clean original
            if (!PeImportInjector.hasImport(exeFile)) {
                exeFile.copyTo(rowBackup, overwrite = true)
            }
        }

        // Wait briefly if previous game process still holds file lock on Minecraft.Windows.exe
        if (exeFile.exists()) {
            waitForFileWritable(exeFile, timeoutMs = 3000L)
        }

        // Clear old staged preload DLLs before repopulating
        preloadDir.listFiles { f -> f.isFile && f.extension.equals("dll", ignoreCase = true) }
            ?.forEach { runCatching { it.delete() } }

        val enabledMods = listInstalledMods(versionDir).filter { it.isEnable }
        val preLoadMods = enabledMods.filter { it.isPreLoad }
        val delayedMods = enabledMods.filter { !it.isPreLoad }.mapNotNull { mod ->
            val f = File(modsDir(versionDir), mod.fileName)
            if (f.exists()) f to mod.injectDelay else null
        }

        val leviEnabled = BedrockLeviLaminaManager.prepareForLaunch(versionDir, preloadDir)
        val needsPreLoad = preLoadMods.isNotEmpty() || leviEnabled

        var usedPreLoad = false
        if (needsPreLoad && exeFile.exists()) {
            if (leviEnabled && vcRuntimeFile.isFile) {
                runCatching {
                    Files.move(vcRuntimeFile.toPath(), vcRuntimeBackup.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    println("[MD3L-PreLoad] 已迁移隔离版冲突运行库 vcruntime140_1.dll 至 config/md3l/row/")
                }.onFailure { println("[MD3L-PreLoad] 迁移 vcruntime140_1.dll 失败: ${it.message}") }
            }
            // Copy enabled PreLoad DLL mods into <versionDir>/preload/
            for (mod in preLoadMods) {
                val src = File(modsDir(versionDir), mod.fileName)
                if (src.exists()) {
                    src.copyTo(File(preloadDir, src.name), overwrite = true)
                }
            }

            // Ensure PreLoad.NET.dll exists in LauncherDirs.dataDir/preload/ and stage to <versionDir>/PreLoad.NET.dll
            val preLoadDll = runCatching { PreLoadDllStore.ensureLatestDll() }.getOrNull()
            if (preLoadDll != null && preLoadDll.exists()) {
                preLoadDll.copyTo(File(versionDir, "PreLoad.NET.dll"), overwrite = true)
                if (rowBackup.exists()) {
                    rowBackup.copyTo(exeFile, overwrite = true)
                }
                PeImportInjector.injectImport(exeFile, "PreLoad.NET.dll", "DllMain")
                usedPreLoad = true
                println("[MD3L-PreLoad] 已准备 PreLoad.NET 注入 (${preLoadMods.size} 个原生前置 + LeviLamina=$leviEnabled)")
            } else {
                println("[MD3L-PreLoad] PreLoad.NET.dll 未就绪，跳过 EXE 导入表注入（原版启动）")
            }
        } else {
            if (!leviEnabled && !vcRuntimeFile.exists() && vcRuntimeBackup.isFile) {
                runCatching { Files.move(vcRuntimeBackup.toPath(), vcRuntimeFile.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            }
            if (exeFile.exists() && rowBackup.exists() && PeImportInjector.hasImport(exeFile)) {
                // Restore clean original EXE when no PreLoad mods or LeviLamina are enabled
                runCatching { rowBackup.copyTo(exeFile, overwrite = true) }
                File(versionDir, "PreLoad.NET.dll").delete()
            }
        }

        LaunchInjectionPlan(
            usedPreLoadNet = usedPreLoad,
            delayedInjectTargets = delayedMods,
        )
    }

    private fun waitForFileWritable(file: File, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val unlocked = runCatching {
                java.io.RandomAccessFile(file, "rw").use { true }
            }.getOrDefault(false)
            if (unlocked) return
            Thread.sleep(150)
        }
    }

    private interface RawKernel32 : Library {
        fun OpenProcess(dwDesiredAccess: Int, bInheritHandle: Boolean, dwProcessId: Int): Pointer?
        fun VirtualAllocEx(hProcess: Pointer, lpAddress: Pointer?, dwSize: Int, flAllocationType: Int, flProtect: Int): Pointer?
        fun WriteProcessMemory(hProcess: Pointer, lpBaseAddress: Pointer, lpBuffer: Pointer, nSize: Int, lpNumberOfBytesWritten: IntByReference?): Boolean
        fun GetModuleHandleW(lpModuleName: CharArray): Pointer?
        fun GetProcAddress(hModule: Pointer, lpProcName: String): Pointer?
        fun CreateRemoteThread(
            hProcess: Pointer,
            lpThreadAttributes: Pointer?,
            dwStackSize: Int,
            lpStartAddress: Pointer,
            lpParameter: Pointer?,
            dwCreationFlags: Int,
            lpThreadId: IntByReference?
        ): Pointer?
        fun WaitForSingleObject(hHandle: Pointer, dwMilliseconds: Int): Int
        fun VirtualFreeEx(hProcess: Pointer, lpAddress: Pointer, dwSize: Int, dwFreeType: Int): Boolean
        fun CloseHandle(hObject: Pointer): Boolean
    }

    private val kernel32: RawKernel32? by lazy {
        runCatching { Native.load("kernel32", RawKernel32::class.java) }.getOrNull()
    }

    /**
     * Spawns background workers on Windows to inject non-PreLoad DLL mods after each mod's configured delay (ms).
     */
    fun scheduleDelayedInjections(pid: Long, targets: List<Pair<File, Int>>) {
        if (targets.isEmpty() || pid <= 0L) return
        val k32 = kernel32 ?: run {
            println("[MD3L-DLL] Kernel32 不可用，跳过远程 DLL 注入")
            return
        }
        for ((dllFile, delayMs) in targets) {
            thread(isDaemon = true, name = "md3l-dll-inject-${dllFile.name}") {
                try {
                    if (delayMs > 0) Thread.sleep(delayMs.toLong())
                    if (!ProcessHandle.of(pid).map { it.isAlive }.orElse(false)) return@thread
                    val ok = injectDllRemote(k32, pid.toInt(), dllFile.absolutePath)
                    println("[MD3L-DLL] 注入 ${dllFile.name} (PID=$pid, delay=${delayMs}ms) -> $ok")
                } catch (e: Throwable) {
                    println("[MD3L-DLL] 注入异常 ${dllFile.name}: ${e.message}")
                }
            }
        }
    }

    private fun injectDllRemote(k32: RawKernel32, pid: Int, dllPath: String): Boolean {
        val processAllAccess = 0x001F0FFF
        val memCommitReserve = 0x3000
        val pageReadWrite = 0x04
        val memRelease = 0x8000

        val hProc = k32.OpenProcess(processAllAccess, false, pid) ?: return false
        var remoteMem: Pointer? = null
        try {
            val wideBytes = (dllPath + "\u0000").toByteArray(Charsets.UTF_16LE)
            val memBuf = Memory(wideBytes.size.toLong()).apply { write(0, wideBytes, 0, wideBytes.size) }
            remoteMem = k32.VirtualAllocEx(hProc, null, wideBytes.size, memCommitReserve, pageReadWrite) ?: return false
            if (!k32.WriteProcessMemory(hProc, remoteMem, memBuf, wideBytes.size, null)) return false

            val hKernel32 = k32.GetModuleHandleW("kernel32.dll\u0000".toCharArray()) ?: return false
            val loadLibW = k32.GetProcAddress(hKernel32, "LoadLibraryW") ?: return false
            val hThread = k32.CreateRemoteThread(hProc, null, 0, loadLibW, remoteMem, 0, null) ?: return false
            try {
                k32.WaitForSingleObject(hThread, 15_000)
            } finally {
                k32.CloseHandle(hThread)
            }
            return true
        } finally {
            if (remoteMem != null) {
                runCatching { k32.VirtualFreeEx(hProc, remoteMem, 0, memRelease) }
            }
            k32.CloseHandle(hProc)
        }
    }
}
