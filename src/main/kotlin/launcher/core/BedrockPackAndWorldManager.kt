package launcher.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Unified Bedrock Edition Resource Pack / Behavior Pack / Skin / WorldTemplate / Addon / World / Mod
 * analyzer, auto-importer, and isolation path resolver modeled after BedrockBoot's
 * ResourcePackAnalysis / ArchiveCheck / IsolationCore — using strictly MD3L paths.
 */
object BedrockPackAndWorldManager {

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    enum class BedrockPackKind(val folderName: String, val label: String) {
        Resource("resource_packs", "资源包"),
        Behavior("behavior_packs", "行为包"),
        Skin("skin_packs", "皮肤包"),
        WorldTemplate("world_templates", "世界模板"),
        World("minecraftWorlds", "地图存档"),
        LeviMod("levilamina", "LeviLamina 模组"),
        DllMod("dll_mod", "DLL 模组"),
        Unknown("behavior_packs", "扩展包"),
    }

    data class ImportedItemSummary(
        val name: String,
        val kind: BedrockPackKind,
        val targetPath: File,
    )

    data class ImportResult(
        val items: List<ImportedItemSummary>,
        val message: String,
    )

    data class ScannedPackInfo(
        val folderName: String,
        val dir: File,
        val displayName: String,
        val description: String,
        val uuid: String,
        val version: String,
        val kind: BedrockPackKind,
        val iconFile: File?,
        val sizeBytes: Long,
        val isEnabled: Boolean = true,
    )

    data class ScannedWorldInfo(
        val folderName: String,
        val dir: File,
        val levelName: String,
        val sizeBytes: Long,
        val lastModified: Long,
        val iconFile: File?,
        val hasEditor: Boolean,
    )

    @Serializable
    data class PlayerPlayStats(
        val totalPlaySeconds: Long = 0L,
        val totalSessions: Int = 0,
        val lastPlayedAt: Long = 0L,
    )

    // ── Unified MD3L Isolation / com.mojang Resolver ──────────────────────────

    fun normalizeVersionId(versionId: String): String =
        versionId.removePrefix("Bedrock ").trim()

    /**
     * Resolves the canonical `com.mojang` profile directory for a Bedrock instance.
     * Ensures BedrockLaunchEngine, PackManager, WorldManager, and CurseForge Auto-Import
     * always share the exact same folder.
     */
    fun resolveComMojangDir(
        minecraftDir: String,
        versionId: String,
        versionDir: File? = null,
    ): File {
        val cleanId = normalizeVersionId(versionId.ifBlank { versionDir?.name.orEmpty() })
        val settings = runCatching { kotlinx.coroutines.runBlocking { AppSettings.load() } }.getOrNull()
        val effectiveMcDir = minecraftDir.takeIf { it.isNotBlank() }
            ?: versionDir?.parentFile?.parentFile?.absolutePath
            ?: settings?.minecraftDir?.takeIf { it.isNotBlank() }
            ?: File("mc").absolutePath

        // 1. Check explicit MD3L custom profiles dir first
        val customProfilesDir = settings?.bedrockProfilesDir?.takeIf { it.isNotBlank() }
        if (customProfilesDir != null) {
            val md3lRoot = File(customProfilesDir, "md3l_profiles")
            return pickExistingOrCreate(
                File(md3lRoot, "$cleanId/com.mojang"),
                File(md3lRoot, "Bedrock $cleanId/com.mojang"),
            )
        }

        // 2. Check MD3L instance isolation dir (<versionDir>/config/md3l/isolation/com.mojang)
        val instanceDir = versionDir ?: File(effectiveMcDir, "bedrock_versions/$cleanId")
        val md3lIsolation = File(instanceDir, "config/md3l/isolation/games/com.mojang")
        if (hasAnyBedrockContent(md3lIsolation)) return md3lIsolation

        // 3. Check standard MD3L profiles dir (<minecraftDir>/bedrock_profiles/<id>/com.mojang)
        val profilesBase = File(effectiveMcDir, "bedrock_profiles")
        val prefixed = File(profilesBase, "Bedrock $cleanId/com.mojang")
        val cleanProfile = File(profilesBase, "$cleanId/com.mojang")
        if (hasAnyBedrockContent(prefixed)) return prefixed
        if (hasAnyBedrockContent(cleanProfile)) return cleanProfile

        // 4. Fallback: check UWP LocalState/md3l_profiles if previously migrated
        val localAppData = System.getenv("LOCALAPPDATA")
        if (!localAppData.isNullOrBlank()) {
            val uwpProfiles = File(localAppData, "Packages").listFiles { f ->
                f.isDirectory && (
                    f.name.startsWith("Microsoft.MinecraftUWP", true) ||
                        f.name.startsWith("Microsoft.MinecraftWindows", true)
                    )
            }?.firstOrNull()?.let { File(it, "LocalState/md3l_profiles") }
            if (uwpProfiles != null && uwpProfiles.isDirectory) {
                val uwpPrefixed = File(uwpProfiles, "Bedrock $cleanId/com.mojang")
                val uwpClean = File(uwpProfiles, "$cleanId/com.mojang")
                if (hasAnyBedrockContent(uwpPrefixed)) return uwpPrefixed
                if (hasAnyBedrockContent(uwpClean)) return uwpClean
            }
        }

        // Default canonical path inside <minecraftDir>/bedrock_profiles/<cleanId>/com.mojang
        return cleanProfile.apply { mkdirs() }
    }

    private fun pickExistingOrCreate(preferred: File, legacy: File): File {
        if (hasAnyBedrockContent(legacy) && !hasAnyBedrockContent(preferred)) return legacy
        return preferred.apply { mkdirs() }
    }

    private fun hasAnyBedrockContent(comMojang: File): Boolean {
        if (!comMojang.isDirectory) return false
        return listOf("minecraftWorlds", "behavior_packs", "resource_packs", "skin_packs", "world_templates")
            .any { sub -> File(comMojang, sub).listFiles()?.isNotEmpty() == true }
    }

    fun resolveDefaultBedrockInstance(minecraftDir: String = ""): LocalVersion? {
        val settings = runCatching { kotlinx.coroutines.runBlocking { AppSettings.load() } }.getOrNull()
        val mcDir = minecraftDir.takeIf { it.isNotBlank() } ?: settings?.minecraftDir.orEmpty()
        if (mcDir.isBlank()) return null
        val list = runCatching { kotlinx.coroutines.runBlocking { VersionScanner.scanBedrock(mcDir) } }.getOrDefault(emptyList())
        if (list.isEmpty()) return null
        val last = settings?.lastVersionId.orEmpty()
        return list.firstOrNull { it.id == last || normalizeVersionId(it.id) == normalizeVersionId(last) }
            ?: list.first()
    }

    // ── Smart Resource Analyzer & Auto-Importer ───────────────────────────────

    /**
     * Automatically inspects any downloaded or user-selected Bedrock file
     * (.mcaddon, .mcpack, .mcworld, .mctemplate, .zip, .dll) and imports all contained
     * packs, worlds, skin packs, LeviLamina mods, or DLL mods into the target Bedrock instance.
     */
    fun analyzeAndImportArchive(
        archiveFile: File,
        versionId: String,
        versionDir: File,
        minecraftDir: String,
        contentTypeHint: String = "",
    ): ImportResult {
        require(archiveFile.exists() && archiveFile.isFile) { "文件不存在: ${archiveFile.absolutePath}" }
        val ext = archiveFile.extension.lowercase()

        if (ext == "dll") {
            val dllMod = BedrockDllModManager.importLocalDll(versionDir, archiveFile)
            return ImportResult(
                items = listOf(ImportedItemSummary(dllMod.displayName, BedrockPackKind.DllMod, File(BedrockDllModManager.modsDir(versionDir), dllMod.fileName))),
                message = "已导入 DLL 模组「${dllMod.displayName}」到 config/md3l/mods/",
            )
        }

        val comMojang = resolveComMojangDir(minecraftDir, versionId, versionDir)
        comMojang.mkdirs()

        val tempDir = File(LauncherDirs.dataDir, "temp/import_${UUID.randomUUID()}").also { it.mkdirs() }
        val imported = mutableListOf<ImportedItemSummary>()
        try {
            if (ext in listOf("mcworld", "mctemplate") && contentTypeHint != "addon") {
                extractArchiveSafely(archiveFile, tempDir)
                val summary = importWorldFromExtracted(tempDir, archiveFile.nameWithoutExtension, comMojang)
                imported += summary
            } else {
                extractArchiveSafely(archiveFile, tempDir)

                // 1. Check if it's a zipped world archive (contains level.dat / levelname.txt)
                val levelDat = tempDir.walkTopDown().firstOrNull { it.isFile && it.name.equals("level.dat", true) }
                if (levelDat != null || contentTypeHint == "map") {
                    val worldRoot = levelDat?.parentFile ?: resolveSingleTopDirOrSelf(tempDir)
                    val summary = importWorldFromExtracted(worldRoot, archiveFile.nameWithoutExtension, comMojang)
                    imported += summary
                } else {
                    // 2. Recursively expand any nested .mcpack / .mcworld / .zip inside a .mcaddon or bundle
                    val nestedArchives = tempDir.walkTopDown()
                        .filter { it.isFile && it.extension.lowercase() in setOf("mcpack", "mcaddon", "mcworld") }
                        .toList()
                    for ((idx, nested) in nestedArchives.withIndex()) {
                        if (nested.extension.equals("mcworld", true)) {
                            val subTmp = File(tempDir, "_world_$idx").also { it.mkdirs() }
                            extractArchiveSafely(nested, subTmp)
                            imported += importWorldFromExtracted(subTmp, nested.nameWithoutExtension, comMojang)
                        } else {
                            val subTmp = File(tempDir, "_pack_$idx").also { it.mkdirs() }
                            extractArchiveSafely(nested, subTmp)
                            imported += collectAndInstallPacksFromTree(subTmp, comMojang, versionDir, contentTypeHint)
                        }
                    }

                    // 3. Also scan remaining loose manifest.json trees (standard .mcpack / unpacked .mcaddon / LeviLamina zip)
                    if (nestedArchives.isEmpty()) {
                        imported += collectAndInstallPacksFromTree(tempDir, comMojang, versionDir, contentTypeHint)
                    }
                }
            }

            if (imported.isEmpty()) {
                throw IllegalStateException("未在 ${archiveFile.name} 中识别到有效的基岩版资源清单 (manifest.json / level.dat)")
            }

            // Mirror active GDK junction when possible so in-game detection is immediate
            runCatching {
                val engine = BedrockLaunchEngine()
                val cleanId = normalizeVersionId(versionId.ifBlank { versionDir.name })
                engine.syncComMojangJunctionsForImport(comMojang, cleanId)
            }

            val summaryText = imported.joinToString("、") { "${it.kind.label}:${it.name}" }
            return ImportResult(
                items = imported,
                message = "✓ 成功自动导入 (${imported.size}): $summaryText",
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun collectAndInstallPacksFromTree(
        rootDir: File,
        comMojang: File,
        versionDir: File,
        contentTypeHint: String,
    ): List<ImportedItemSummary> {
        val results = mutableListOf<ImportedItemSummary>()
        val manifests = rootDir.walkTopDown()
            .filter { it.isFile && it.name.equals("manifest.json", true) && !it.path.contains("_pack_") && !it.path.contains("_world_") }
            .toList()

        // Deduplicate nested subpack manifests that live inside a parent pack folder already discovered
        val manifestRoots = manifests.mapNotNull { it.parentFile }.distinctBy { it.canonicalPath }
        val topPackRoots = manifestRoots.filter { candidate ->
            manifestRoots.none { other ->
                other.canonicalPath != candidate.canonicalPath &&
                    candidate.canonicalPath.startsWith(other.canonicalPath + File.separator)
            }
        }

        for (packRoot in topPackRoots) {
            val mf = File(packRoot, "manifest.json")
            val parsed = runCatching { json.parseToJsonElement(mf.readText(Charsets.UTF_8)).jsonObject }.getOrNull()

            // Detect LeviLamina native mod manifest (e.g. has "entry" pointing to .dll or "type": "native" / lip.toml)
            val entryField = parsed?.get("entry")?.jsonPrimitive?.contentOrNull
            if (!entryField.isNullOrBlank() || File(packRoot, "lip.toml").exists() || File(packRoot, "tooth.json").exists()) {
                val modName = sanitizeName(parsed?.get("name")?.jsonPrimitive?.contentOrNull ?: packRoot.name)
                val dest = File(BedrockLeviLaminaManager.llModsDir(versionDir), modName)
                copyDirectory(packRoot, dest)
                results += ImportedItemSummary(modName, BedrockPackKind.LeviMod, dest)
                continue
            }

            val kind = detectBedrockPackKind(parsed, contentTypeHint)
            val header = parsed?.get("header")?.jsonObject
            val rawName = header?.get("name")?.jsonPrimitive?.contentOrNull ?: packRoot.name
            val displayName = stripMinecraftColorCodes(rawName).ifBlank { packRoot.name }
            val uuid = header?.get("uuid")?.jsonPrimitive?.contentOrNull?.replace("-", "")
            val folderName = uuid?.takeIf { it.isNotBlank() } ?: sanitizeName(displayName)

            val destBase = File(comMojang, kind.folderName).also { it.mkdirs() }
            val destDir = File(destBase, folderName)
            if (destDir.exists()) destDir.deleteRecursively()
            copyDirectory(packRoot, destDir)

            results += ImportedItemSummary(displayName, kind, destDir)
        }
        return results
    }

    private fun detectBedrockPackKind(
        manifestObj: kotlinx.serialization.json.JsonObject?,
        contentTypeHint: String,
    ): BedrockPackKind {
        val modules = manifestObj?.get("modules")?.jsonArray
        val types = modules?.mapNotNull {
            it.jsonObject["type"]?.jsonPrimitive?.contentOrNull?.lowercase()
        } ?: emptyList()

        return when {
            "resources" in types -> BedrockPackKind.Resource
            "data" in types || "script" in types -> BedrockPackKind.Behavior
            "skin_pack" in types || "skin" in types -> BedrockPackKind.Skin
            "world_template" in types || "template" in types -> BedrockPackKind.WorldTemplate
            contentTypeHint == "texture_pack" -> BedrockPackKind.Resource
            contentTypeHint == "skin" -> BedrockPackKind.Skin
            contentTypeHint == "map" -> BedrockPackKind.World
            else -> BedrockPackKind.Behavior
        }
    }

    private fun importWorldFromExtracted(
        extractedRoot: File,
        fallbackName: String,
        comMojang: File,
    ): ImportedItemSummary {
        val levelDat = extractedRoot.walkTopDown().firstOrNull { it.isFile && it.name.equals("level.dat", true) }
        val worldSource = levelDat?.parentFile ?: resolveSingleTopDirOrSelf(extractedRoot)

        val levelNameFile = File(worldSource, "levelname.txt")
        val rawLevelName = if (levelNameFile.isFile) {
            runCatching { levelNameFile.readText(Charsets.UTF_8).trim() }.getOrNull()
        } else null
        val displayName = stripMinecraftColorCodes(rawLevelName?.takeIf { it.isNotBlank() } ?: fallbackName)

        val worldsDir = File(comMojang, "minecraftWorlds").also { it.mkdirs() }
        val baseSlug = sanitizeName(fallbackName).ifBlank { sanitizeName(displayName) }.ifBlank { "World" }
        var destDir = File(worldsDir, baseSlug)
        var counter = 1
        while (destDir.exists()) {
            destDir = File(worldsDir, "${baseSlug}_$counter")
            counter++
        }
        copyDirectory(worldSource, destDir)
        return ImportedItemSummary(displayName, BedrockPackKind.World, destDir)
    }

    // ── Pack & World Scanning / Management ────────────────────────────────────

    fun scanPacks(comMojang: File, kindFilter: BedrockPackKind? = null): List<ScannedPackInfo> {
        val kinds = if (kindFilter != null) listOf(kindFilter)
        else listOf(BedrockPackKind.Behavior, BedrockPackKind.Resource, BedrockPackKind.Skin, BedrockPackKind.WorldTemplate)

        val result = mutableListOf<ScannedPackInfo>()
        for (kind in kinds) {
            val baseDir = File(comMojang, kind.folderName)
            if (!baseDir.isDirectory) continue
            baseDir.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
                val mf = File(dir, "manifest.json")
                val obj = if (mf.isFile) runCatching { json.parseToJsonElement(mf.readText(Charsets.UTF_8)).jsonObject }.getOrNull() else null
                val header = obj?.get("header")?.jsonObject
                val rawName = header?.get("name")?.jsonPrimitive?.contentOrNull ?: dir.name
                val desc = header?.get("description")?.jsonPrimitive?.contentOrNull ?: ""
                val uuid = header?.get("uuid")?.jsonPrimitive?.contentOrNull ?: ""
                val ver = header?.get("version")?.jsonArray?.mapNotNull { it.jsonPrimitive.intOrNull }?.joinToString(".") ?: ""
                val icon = File(dir, "pack_icon.png").takeIf { it.isFile }
                val size = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                result += ScannedPackInfo(
                    folderName = dir.name,
                    dir = dir,
                    displayName = stripMinecraftColorCodes(rawName).ifBlank { dir.name },
                    description = stripMinecraftColorCodes(desc),
                    uuid = uuid,
                    version = ver,
                    kind = kind,
                    iconFile = icon,
                    sizeBytes = size,
                )
            }
        }
        return result.sortedBy { it.displayName.lowercase() }
    }

    fun scanWorlds(comMojang: File): List<ScannedWorldInfo> {
        val worldsDir = File(comMojang, "minecraftWorlds")
        if (!worldsDir.isDirectory) return emptyList()
        return worldsDir.listFiles()?.filter { it.isDirectory }?.map { dir ->
            val levelNameFile = File(dir, "levelname.txt")
            val rawName = if (levelNameFile.isFile) runCatching { levelNameFile.readText(Charsets.UTF_8).trim() }.getOrNull() else null
            val display = stripMinecraftColorCodes(rawName?.takeIf { it.isNotBlank() } ?: dir.name)
            val icon = File(dir, "world_icon.jpeg").takeIf { it.isFile }
                ?: File(dir, "world_icon.png").takeIf { it.isFile }
            val size = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val lastMod = File(dir, "level.dat").takeIf { it.isFile }?.lastModified() ?: dir.lastModified()
            ScannedWorldInfo(
                folderName = dir.name,
                dir = dir,
                levelName = display,
                sizeBytes = size,
                lastModified = lastMod,
                iconFile = icon,
                hasEditor = File(dir, "editor").isDirectory,
            )
        }?.sortedByDescending { it.lastModified } ?: emptyList()
    }

    fun renameWorld(worldDir: File, newName: String) {
        val trimmed = newName.trim()
        require(trimmed.isNotBlank()) { "地图名称不能为空" }
        File(worldDir, "levelname.txt").writeText(trimmed, Charsets.UTF_8)
    }

    fun backupWorldToMd3l(worldDir: File, levelName: String): File {
        val backupRoot = File(LauncherDirs.dataDir, "backups/worlds").also { it.mkdirs() }
        val safeName = sanitizeName(levelName).ifBlank { worldDir.name }
        val outFile = File(backupRoot, "${safeName}_${System.currentTimeMillis()}.mcworld")
        exportDirectoryAsZip(worldDir, outFile)
        return outFile
    }

    fun exportDirectoryAsZip(sourceDir: File, destZip: File) {
        destZip.parentFile?.mkdirs()
        ZipOutputStream(destZip.outputStream().buffered()).use { zos ->
            sourceDir.walkTopDown().forEach { file ->
                if (file.isFile) {
                    val entryName = sourceDir.toPath().relativize(file.toPath()).toString().replace('\\', '/')
                    zos.putNextEntry(ZipEntry(entryName))
                    file.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }
    }

    // ── Player Stats Tracking (MD3L config/md3l/playerdata.json) ──────────────

    fun recordSessionPlayTime(versionDir: File, durationMillis: Long) {
        if (durationMillis <= 0L) return
        val cfgFile = File(versionDir, "config/md3l/playerdata.json")
        cfgFile.parentFile?.mkdirs()
        val prev = if (cfgFile.isFile) {
            runCatching { json.decodeFromString<PlayerPlayStats>(cfgFile.readText(Charsets.UTF_8)) }
                .getOrDefault(PlayerPlayStats())
        } else PlayerPlayStats()
        val updated = prev.copy(
            totalPlaySeconds = prev.totalPlaySeconds + (durationMillis / 1000L),
            totalSessions = prev.totalSessions + 1,
            lastPlayedAt = System.currentTimeMillis(),
        )
        runCatching { cfgFile.writeText(json.encodeToString(updated), Charsets.UTF_8) }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    fun stripMinecraftColorCodes(text: String): String =
        text.replace(Regex("""§."""), "").trim()

    private fun sanitizeName(raw: String): String =
        raw.trim().replace(Regex("""[\\/:*?"<>|]"""), "_").take(80)

    private fun resolveSingleTopDirOrSelf(dir: File): File {
        val children = dir.listFiles()?.filter { it.name != "__MACOSX" } ?: return dir
        return if (children.size == 1 && children[0].isDirectory) children[0] else dir
    }

    private fun extractArchiveSafely(archive: File, destDir: File) {
        ZipFile(archive).use { zip ->
            val destCanonical = destDir.canonicalPath
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val out = File(destDir, entry.name)
                if (!out.canonicalPath.startsWith(destCanonical)) continue
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        out.outputStream().use { output -> input.copyTo(output, 65536) }
                    }
                }
            }
        }
    }

    private fun copyDirectory(src: File, dest: File) {
        if (!src.exists()) return
        if (src.isFile) {
            dest.parentFile?.mkdirs()
            src.copyTo(dest, overwrite = true)
            return
        }
        dest.mkdirs()
        src.listFiles()?.forEach { child ->
            copyDirectory(child, File(dest, child.name))
        }
    }
}
