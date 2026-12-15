package launcher.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * Full LeviLamina loader & Lip/levimc.org v4 mod manager aligned with BedrockBoot's
 * LeviLamina / LipClient / LeviModsSource / LeviLaminaVersionDb architecture.
 * All storage paths strictly use MD3L directories:
 * - <versionDir>/config/md3l/levilamina/
 * - <modDir>/.md3l/source.json & .md3l/icon.png
 */
object BedrockLeviLaminaManager {

    private const val VERSION_DB_URL =
        "https://github.com/LiteLDev/levilamina-client-version-db/raw/main/v2/version-db.json"
    private const val LEVI_API_BASE = "https://levimc.org/api/v4/mods"
    private const val INDEX_TTL_MS = 30 * 60 * 1000L

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    @Serializable
    data class LeviModSummary(
        val id: String,
        val name: String,
        val description: String = "",
        val owner: String = "",
        val logo: String = "",
        val tags: List<String> = emptyList(),
        val side: List<String> = emptyList(),
        val platform: List<String> = emptyList(),
        val gameVersions: List<String> = emptyList(),
        val stars: Int = 0,
        val downloads: Int = 0,
        val url: String = "",
    )

    data class LeviModVersionInfo(
        val version: String,
        val prerelease: Boolean = false,
        val releaseUrl: String = "",
        val manifestUrl: String = "",
        val variantLabels: List<String> = emptyList(),
    )

    data class LeviModDetail(
        val summary: LeviModSummary,
        val repository: String = "",
        val license: String = "",
        val latestVersion: String = "",
        val readme: String = "",
        val versions: List<LeviModVersionInfo> = emptyList(),
    )

    @Serializable
    data class LeviLoaderConfig(
        val enabled: Boolean = true,
        val version: String = "",
        val mcVersion: String = "",
        val installedAt: Long = 0L,
    )

    @Serializable
    data class InstalledModSource(
        val id: String = "",
        val name: String = "",
        val version: String = "",
        val variant: String = "",
        val manifestUrl: String = "",
        val logoUrl: String = "",
        val installedAt: Long = System.currentTimeMillis(),
    )

    data class InstalledLeviMod(
        val folderName: String,
        val folder: File,
        val name: String,
        val version: String,
        val description: String = "",
        val author: String = "",
        val enabled: Boolean = true,
        val isLoaderCore: Boolean = false,
        val sourceId: String = "",
        val iconFile: File? = null,
        val latestRemoteVersion: String? = null,
    ) {
        val hasUpdate: Boolean
            get() = !latestRemoteVersion.isNullOrBlank() &&
                version.isNotBlank() &&
                compareSemver(latestRemoteVersion.removePrefix("v"), version.removePrefix("v")) > 0
    }

    data class LipPlacement(
        val type: String = "dir",
        val src: String = "",
        val dest: String = "",
    )

    data class LipAsset(
        val type: String = "",
        val urls: List<String> = emptyList(),
        val placements: List<LipPlacement> = emptyList(),
    )

    data class LipVariant(
        val label: String = "",
        val side: String = "",
        val platform: String = "",
        val dependencies: Map<String, String> = emptyMap(),
        val assets: List<LipAsset> = emptyList(),
    )

    data class LipManifest(
        val version: String = "",
        val name: String = "",
        val variants: List<LipVariant> = emptyList(),
    )

    // ── MD3L Directory Helpers ────────────────────────────────────────────────

    fun leviBaseDir(versionDir: File): File = File(versionDir, "config/md3l/levilamina")

    fun llModsDir(versionDir: File): File = File(leviBaseDir(versionDir), "ll.mods")

    fun preLoaderDir(versionDir: File): File = File(leviBaseDir(versionDir), "preloader")

    fun runtimeDataEntry(versionDir: File): File = File(leviBaseDir(versionDir), "bedrock_runtime_data")

    fun configFile(versionDir: File): File = File(leviBaseDir(versionDir), "config.json")

    fun readLoaderConfig(versionDir: File): LeviLoaderConfig? {
        val cfg = configFile(versionDir)
        if (!cfg.exists()) return null
        return runCatching { json.decodeFromString<LeviLoaderConfig>(cfg.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun isLeviLaminaInstalled(versionDir: File): Boolean {
        val llDir = File(llModsDir(versionDir), "LeviLamina")
        val hasPreLoader = findPreLoaderDll(versionDir) != null
        return llDir.exists() && hasPreLoader
    }

    fun isLeviLaminaEnabled(versionDir: File): Boolean {
        val cfg = readLoaderConfig(versionDir) ?: return false
        return cfg.enabled && isLeviLaminaInstalled(versionDir)
    }

    fun setLeviLaminaEnabled(versionDir: File, enabled: Boolean) {
        val current = readLoaderConfig(versionDir) ?: LeviLoaderConfig(enabled = enabled)
        configFile(versionDir).parentFile?.mkdirs()
        configFile(versionDir).writeText(json.encodeToString(current.copy(enabled = enabled)), Charsets.UTF_8)
    }

    // ── Version DB ────────────────────────────────────────────────────────────

    private fun versionDbCacheFile(): File {
        val dir = File(LauncherDirs.dataDir, "cache")
        dir.mkdirs()
        return File(dir, "levilamina_version_db.json")
    }

    suspend fun fetchVersionDb(forceRefresh: Boolean = false): Map<String, List<String>> = withContext(Dispatchers.IO) {
        val cache = versionDbCacheFile()
        if (!forceRefresh && cache.exists() && cache.length() > 50 &&
            System.currentTimeMillis() - cache.lastModified() < INDEX_TTL_MS
        ) {
            val cached = runCatching { parseVersionDb(cache.readText(Charsets.UTF_8)) }.getOrNull()
            if (!cached.isNullOrEmpty()) return@withContext cached
        }

        val text = runCatching { GithubMirrorDownloader.fetchText(VERSION_DB_URL, timeoutSec = 12) }.getOrNull()
        if (!text.isNullOrBlank()) {
            val parsed = runCatching { parseVersionDb(text) }.getOrNull()
            if (!parsed.isNullOrEmpty()) {
                runCatching { cache.writeText(text, Charsets.UTF_8) }
                return@withContext parsed
            }
        }

        if (cache.exists() && cache.length() > 50) {
            return@withContext runCatching { parseVersionDb(cache.readText(Charsets.UTF_8)) }.getOrDefault(emptyMap())
        }
        emptyMap()
    }

    private fun parseVersionDb(raw: String): Map<String, List<String>> {
        val root = json.parseToJsonElement(raw).jsonObject
        val versionsObj = root["versions"]?.jsonObject ?: return emptyMap()
        return versionsObj.mapValues { (_, v) ->
            v.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }
        }
    }

    suspend fun getCompatibleLeviVersions(mcVersion: String, forceRefresh: Boolean = false): List<String> {
        val db = fetchVersionDb(forceRefresh)
        val cleanMc = mcVersion.trim()
        val exact = db[cleanMc]
        if (!exact.isNullOrEmpty()) return exact.sortedWith { a, b -> compareSemver(b, a) }

        val targetNums = normalizeBedrockVersionParts(cleanMc)
        val normalizedMatch = db.entries.firstOrNull { (k, _) ->
            normalizeBedrockVersionParts(k) == targetNums
        }?.value
        if (!normalizedMatch.isNullOrEmpty()) {
            return normalizedMatch.sortedWith { a, b -> compareSemver(b, a) }
        }

        val prefix = targetNums.take(3)
        val prefixMatch = db.entries.firstOrNull { (k, _) ->
            normalizeBedrockVersionParts(k).take(3) == prefix
        }?.value
        return prefixMatch?.sortedWith { a, b -> compareSemver(b, a) } ?: emptyList()
    }

    private fun normalizeBedrockVersionParts(ver: String): List<Int> {
        val nums = ver.split(".").mapNotNull { it.toIntOrNull() }.toMutableList()
        while (nums.size < 4) nums.add(0)
        return nums.take(4)
    }

    // ── levimc.org API v4 Mod Index & Detail ──────────────────────────────────

    private fun modsIndexCacheFile(): File {
        val dir = File(LauncherDirs.dataDir, "cache")
        dir.mkdirs()
        return File(dir, "levi_mods_index.json")
    }

    suspend fun fetchModsIndex(forceRefresh: Boolean = false): List<LeviModSummary> = withContext(Dispatchers.IO) {
        val cache = modsIndexCacheFile()
        if (!forceRefresh && cache.exists() && cache.length() > 100 &&
            System.currentTimeMillis() - cache.lastModified() < INDEX_TTL_MS
        ) {
            val cached = runCatching { parseModsIndex(cache.readText(Charsets.UTF_8)) }.getOrNull()
            if (!cached.isNullOrEmpty()) return@withContext cached
        }

        val text = runCatching { BedrockAdaptiveDownloader.fetchText("$LEVI_API_BASE/index.json", timeoutSec = 20) }.getOrNull()
        if (!text.isNullOrBlank()) {
            val parsed = runCatching { parseModsIndex(text) }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) {
                runCatching { cache.writeText(text, Charsets.UTF_8) }
                return@withContext parsed
            }
        }

        if (cache.exists() && cache.length() > 100) {
            return@withContext runCatching { parseModsIndex(cache.readText(Charsets.UTF_8)) }.getOrDefault(emptyList())
        }
        emptyList()
    }

    private fun parseModsIndex(raw: String): List<LeviModSummary> {
        val root = json.parseToJsonElement(raw).jsonObject
        val arr = root["mods"]?.jsonArray ?: return emptyList()
        return arr.mapNotNull { elem ->
            val obj = elem.jsonObject
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: id.substringAfterLast('/')
            LeviModSummary(
                id = id,
                name = name,
                description = obj["description"]?.jsonPrimitive?.contentOrNull ?: "",
                owner = obj["owner"]?.jsonPrimitive?.contentOrNull ?: "",
                logo = obj["logo"]?.jsonPrimitive?.contentOrNull ?: "",
                tags = obj["tags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
                side = obj["side"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
                platform = obj["platform"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
                gameVersions = obj["gameVersions"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
                stars = obj["stars"]?.jsonPrimitive?.intOrNull ?: 0,
                downloads = obj["downloads"]?.jsonPrimitive?.intOrNull ?: 0,
                url = obj["url"]?.jsonPrimitive?.contentOrNull ?: "",
            )
        }
    }

    suspend fun fetchModDetail(modId: String): LeviModDetail = withContext(Dispatchers.IO) {
        val encodedPath = modId.trim().trimStart('/')
        val url = "$LEVI_API_BASE/$encodedPath/index.json"
        val raw = BedrockAdaptiveDownloader.fetchText(url, timeoutSec = 15)
        val obj = json.parseToJsonElement(raw).jsonObject
        val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: modId
        val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: id.substringAfterLast('/')
        val summary = LeviModSummary(
            id = id,
            name = name,
            description = obj["description"]?.jsonPrimitive?.contentOrNull ?: "",
            owner = obj["owner"]?.jsonPrimitive?.contentOrNull ?: "",
            logo = obj["logo"]?.jsonPrimitive?.contentOrNull ?: "",
            tags = obj["tags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
            side = obj["side"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
            platform = obj["platform"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
            gameVersions = obj["gameVersions"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
            stars = obj["stars"]?.jsonPrimitive?.intOrNull ?: 0,
            downloads = obj["downloads"]?.jsonPrimitive?.intOrNull ?: 0,
            url = obj["url"]?.jsonPrimitive?.contentOrNull ?: "",
        )
        val readmes = obj["readmes"]?.jsonArray?.mapNotNull { r ->
            val ro = r.jsonObject
            val text = ro["text"]?.jsonPrimitive?.contentOrNull ?: ""
            val lang = ro["lang"]?.jsonPrimitive?.contentOrNull ?: ""
            lang to text
        } ?: emptyList()
        val bestReadme = readmes.firstOrNull { it.first.contains("zh", ignoreCase = true) }?.second
            ?: readmes.firstOrNull()?.second
            ?: ""
        val versions = obj["versions"]?.jsonArray?.mapNotNull { v ->
            val vo = v.jsonObject
            val ver = vo["version"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val pre = vo["prerelease"]?.jsonPrimitive?.booleanOrNull ?: false
            val relUrl = vo["releaseUrl"]?.jsonPrimitive?.contentOrNull ?: ""
            val manUrl = vo["manifestUrl"]?.jsonPrimitive?.contentOrNull ?: ""
            val variantsMap = (vo["variants"] as? JsonObject)?.keys?.toList() ?: emptyList()
            LeviModVersionInfo(
                version = ver,
                prerelease = pre,
                releaseUrl = relUrl,
                manifestUrl = manUrl,
                variantLabels = variantsMap,
            )
        } ?: emptyList()
        val latest = obj["latest"]?.jsonObject?.get("version")?.jsonPrimitive?.contentOrNull
            ?: versions.firstOrNull()?.version
            ?: ""

        LeviModDetail(
            summary = summary,
            repository = obj["repository"]?.jsonPrimitive?.contentOrNull ?: "",
            license = obj["license"]?.jsonPrimitive?.contentOrNull ?: "",
            latestVersion = latest,
            readme = bestReadme,
            versions = versions,
        )
    }

    // ── LeviLamina Three-Piece Concurrent Loader Installation ─────────────────

    suspend fun installLeviLamina(
        versionDir: File,
        mcVersion: String,
        leviVersion: String,
        onProgress: ((Float, String) -> Unit)? = null,
    ) = withContext(Dispatchers.IO) {
        val cleanVer = leviVersion.removePrefix("v").trim()
        require(cleanVer.isNotBlank()) { "LeviLamina 版本号不能为空" }

        val taskId = "levi_loader_${versionDir.name}_$cleanVer"
        fun report(frac: Float, msg: String, status: DownloadHub.TaskStatus = DownloadHub.TaskStatus.Running, err: String = "") {
            val clamped = frac.coerceIn(0f, 1f)
            onProgress?.invoke(clamped, msg)
            DownloadHub.upsert(
                DownloadHub.HubTask(
                    id = taskId,
                    name = "LeviLamina v$cleanVer",
                    type = DownloadHub.TaskType.ResourceDownload,
                    status = status,
                    step = msg,
                    fraction = clamped,
                    error = err,
                )
            )
        }

        try {
            report(0.03f, "正在检查 PreLoad.NET.dll 运行时...")
            PreLoadDllStore.ensureLatestDll()

            report(0.10f, "正在拉取 LeviLamina v$cleanVer 清单 (lip.toml / tooth.json 竞速)...")
            val leviManifest = loadManifestForPackage("github.com/LiteLDev/LeviLamina", cleanVer, null)
            val leviVariant = selectClientVariant(leviManifest, preferredLabel = "")
                ?: throw IOException("LeviLamina v$cleanVer 未找到兼容的 win-x64/client 变体")

            val preLoaderSpec = leviVariant.dependencies.entries
                .firstOrNull { it.key.contains("PreLoader", ignoreCase = true) }?.value
                ?: "*"
            val runtimeDataSpec = leviVariant.dependencies.entries
                .firstOrNull { it.key.contains("bedrock-runtime-data", ignoreCase = true) }?.value
                ?: "*"

            report(0.16f, "正在解析 PreLoader ($preLoaderSpec) 与 RuntimeData ($runtimeDataSpec)...")
            val preLoaderVer = resolveExactOrApiVersion("github.com/LiteLDev/PreLoader", preLoaderSpec)
            val rtdVer = resolveExactOrApiVersion("github.com/LiteLDev/bedrock-runtime-data", runtimeDataSpec)

            // Exact asset URLs matching BedrockBoot's LeviLamina.BuildInstallFiles + manifest fallback
            val manifestLeviUrl = leviVariant.assets.firstOrNull { it.urls.isNotEmpty() }?.urls?.firstOrNull()
                ?.replace("{{version}}", cleanVer)
                ?.replace("{{tooth}}", "github.com/LiteLDev/LeviLamina")
                ?.replace("{{id}}", "github.com/LiteLDev/LeviLamina")
            val leviUrl = manifestLeviUrl
                ?: "https://github.com/LiteLDev/LeviLamina/releases/download/v$cleanVer/levilamina-v$cleanVer-client-release-windows-x64.zip"
            val preLoaderUrl =
                "https://github.com/LiteLDev/PreLoader/releases/download/v$preLoaderVer/preloader-v$preLoaderVer-windows-x64.zip"
            val rtdUrl =
                "https://github.com/LiteLDev/bedrock-runtime-data/releases/download/v$rtdVer/bedrock-runtime-data-v$rtdVer-windows-x64.zip"

            val workDir = File(LauncherDirs.dataDir, "temp/levi_install_${UUID.randomUUID()}").also { it.mkdirs() }
            try {
                val dlMap = ConcurrentHashMap<String, BedrockAdaptiveDownloader.DownloadProgress>()
                var lastUiEmit = 0L

                fun updateAggregateProgress(partName: String, p: BedrockAdaptiveDownloader.DownloadProgress) {
                    dlMap[partName] = p
                    val now = System.currentTimeMillis()
                    if (now - lastUiEmit < 150L) return
                    lastUiEmit = now
                    val totalKnown = dlMap.values.sumOf { if (it.totalBytes > 0) it.totalBytes else 0L }
                    val totalDownloaded = dlMap.values.sumOf { it.downloadedBytes }
                    val totalSpeed = dlMap.values.sumOf { it.speedBytesPerSec }
                    val ratio = if (totalKnown > 0) {
                        (totalDownloaded.toDouble() / totalKnown.toDouble()).toFloat().coerceIn(0f, 1f)
                    } else {
                        (dlMap.size / 3f) * 0.5f
                    }
                    val frac = 0.18f + ratio * 0.68f
                    val dlMb = totalDownloaded / (1024.0 * 1024.0)
                    val totalMb = if (totalKnown > 0) " / ${"%.1f".format(totalKnown / (1024.0 * 1024.0))} MB" else ""
                    val spd = if (totalSpeed > 0) " · ${"%.1f".format(totalSpeed / (1024.0 * 1024.0))} MB/s" else ""
                    report(frac, "并行下载 LeviLamina 三件套: ${"%.1f".format(dlMb)} MB$totalMb$spd")
                }

                val leviZip = File(workDir, "levilamina.zip")
                val preZip = File(workDir, "preloader.zip")
                val rtdZip = File(workDir, "runtime-data.zip")

                // Download all 3 components concurrently!
                coroutineScope {
                    val j1 = async(Dispatchers.IO) {
                        report(0.18f, "正在并行下载 LeviLamina / PreLoader / RuntimeData...")
                        GithubMirrorDownloader.downloadFile(leviUrl, leviZip, expectedMagic = "PK") { p ->
                            updateAggregateProgress("LeviLamina", p)
                        }
                    }
                    val j2 = async(Dispatchers.IO) {
                        GithubMirrorDownloader.downloadFile(preLoaderUrl, preZip, expectedMagic = "PK") { p ->
                            updateAggregateProgress("PreLoader", p)
                        }
                    }
                    val j3 = async(Dispatchers.IO) {
                        GithubMirrorDownloader.downloadFile(rtdUrl, rtdZip, expectedMagic = "PK") { p ->
                            updateAggregateProgress("BedrockRuntime", p)
                        }
                    }
                    listOf(j1, j2, j3).awaitAll()
                }

                report(0.88f, "正在解压安装 LeviLamina 到 config/md3l/levilamina/...")
                val llTarget = llModsDir(versionDir).also { it.mkdirs() }
                File(llTarget, "LeviLamina").deleteRecursively()
                unzipSafely(leviZip, llTarget)

                report(0.92f, "正在解压安装 PreLoader...")
                val preTarget = preLoaderDir(versionDir).also {
                    if (it.exists()) it.deleteRecursively()
                    it.mkdirs()
                }
                unzipSafely(preZip, preTarget)

                report(0.96f, "正在解压安装 bedrock_runtime_data...")
                val rtdExtract = File(workDir, "rtd_extract").also { it.mkdirs() }
                unzipSafely(rtdZip, rtdExtract)
                val baseDir = leviBaseDir(versionDir).also { it.mkdirs() }
                val destRtd = runtimeDataEntry(versionDir)
                val extractedRtdFile = rtdExtract.walkTopDown().firstOrNull {
                    it.isFile && it.name.equals("bedrock_runtime_data", ignoreCase = true)
                }
                if (extractedRtdFile != null) {
                    if (destRtd.isDirectory) destRtd.deleteRecursively()
                    extractedRtdFile.copyTo(destRtd, overwrite = true)
                } else {
                    // Fallback: extract straight into levilamina base dir
                    copyDirectory(rtdExtract, baseDir)
                }

                val cfg = LeviLoaderConfig(
                    enabled = true,
                    version = cleanVer,
                    mcVersion = mcVersion,
                    installedAt = System.currentTimeMillis(),
                )
                configFile(versionDir).parentFile?.mkdirs()
                configFile(versionDir).writeText(json.encodeToString(cfg), Charsets.UTF_8)
                report(1f, "✓ LeviLamina v$cleanVer 安装完成", DownloadHub.TaskStatus.Done)
            } finally {
                workDir.deleteRecursively()
            }
        } catch (e: Throwable) {
            report(0f, "安装失败: ${e.message}", DownloadHub.TaskStatus.Error, e.message ?: "未知错误")
            throw e
        }
    }

    private suspend fun resolveExactOrApiVersion(tooth: String, spec: String): String {
        val clean = spec.trim().removePrefix("v")
        // Fast path when LeviLamina manifest already specifies exact version (e.g. "1.18.0")
        if (Regex("""^\d+\.\d+\.\d+([.-].+)?$""").matches(clean)) {
            return clean
        }
        return resolvePackageVersion(tooth, spec)
    }

    fun uninstallLeviLamina(versionDir: File) {
        val cfg = configFile(versionDir)
        if (cfg.exists()) cfg.delete()
        File(llModsDir(versionDir), "LeviLamina").deleteRecursively()
        preLoaderDir(versionDir).deleteRecursively()
        val rtd = runtimeDataEntry(versionDir)
        if (rtd.isDirectory) rtd.deleteRecursively() else rtd.delete()
    }

    // ── LeviLamina Mod Install / Uninstall / Update Check ─────────────────────

    suspend fun installLeviMod(
        versionDir: File,
        entry: LeviModSummary,
        versionInfo: LeviModVersionInfo,
        variantLabel: String = "",
        onProgress: ((Float, String) -> Unit)? = null,
    ) = withContext(Dispatchers.IO) {
        val cleanVer = versionInfo.version.removePrefix("v").trim()
        onProgress?.invoke(0.08f, "正在加载 ${entry.name} 清单...")
        val manifest = loadManifestForPackage(
            tooth = entry.id,
            version = cleanVer,
            manifestUrl = versionInfo.manifestUrl.takeIf { it.isNotBlank() },
        )
        installPackageWithManifest(
            versionDir = versionDir,
            tooth = entry.id,
            version = cleanVer,
            manifest = manifest,
            preferredLabel = variantLabel,
            installDependencies = true,
            overridePlacementsRoot = null,
            sourceMeta = InstalledModSource(
                id = entry.id,
                name = entry.name,
                version = cleanVer,
                variant = variantLabel,
                manifestUrl = versionInfo.manifestUrl,
                logoUrl = entry.logo,
            ),
            visited = mutableSetOf(),
            onProgress = onProgress,
        )
        onProgress?.invoke(1f, "${entry.name} 安装完成")
    }

    fun listInstalledMods(versionDir: File): List<InstalledLeviMod> {
        val root = llModsDir(versionDir)
        if (!root.exists()) return emptyList()
        val dirs = root.listFiles { f -> f.isDirectory && !f.name.startsWith(".") } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val manifest = File(dir, "manifest.json")
            val sourceFile = File(dir, ".md3l/source.json")
            val iconFile = File(dir, ".md3l/icon.png").takeIf { it.exists() }

            val manObj = if (manifest.exists()) runCatching { json.parseToJsonElement(manifest.readText(Charsets.UTF_8)).jsonObject }.getOrNull() else null
            val srcObj = if (sourceFile.exists()) runCatching { json.decodeFromString<InstalledModSource>(sourceFile.readText(Charsets.UTF_8)) }.getOrNull() else null

            val modName = manObj?.get("name")?.jsonPrimitive?.contentOrNull
                ?: srcObj?.name?.takeIf { it.isNotBlank() }
                ?: dir.name
            val modVersion = srcObj?.version?.takeIf { it.isNotBlank() }
                ?: manObj?.get("version")?.jsonPrimitive?.contentOrNull
                ?: ""
            val desc = manObj?.get("description")?.jsonPrimitive?.contentOrNull ?: ""
            val author = manObj?.get("author")?.jsonPrimitive?.contentOrNull ?: ""
            val disabledMarker = File(dir, ".md3l/disabled")
            val isLoader = dir.name.equals("LeviLamina", ignoreCase = true)

            InstalledLeviMod(
                folderName = dir.name,
                folder = dir,
                name = modName,
                version = modVersion,
                description = desc,
                author = author,
                enabled = !disabledMarker.exists(),
                isLoaderCore = isLoader,
                sourceId = srcObj?.id ?: "",
                iconFile = iconFile,
            )
        }.sortedWith(compareByDescending<InstalledLeviMod> { it.isLoaderCore }.thenBy { it.name.lowercase() })
    }

    fun removeInstalledMod(mod: InstalledLeviMod) {
        if (mod.isLoaderCore) return
        mod.folder.deleteRecursively()
    }

    suspend fun checkModUpdates(installed: List<InstalledLeviMod>): List<InstalledLeviMod> = withContext(Dispatchers.IO) {
        val index = fetchModsIndex()
        val byId = index.associateBy { it.id.lowercase() }
        installed.map { mod ->
            if (mod.isLoaderCore || mod.sourceId.isBlank()) return@map mod
            val summary = byId[mod.sourceId.lowercase()]
            val latestVer = if (summary != null) {
                runCatching { fetchModDetail(summary.id).latestVersion }.getOrNull()
            } else null
            mod.copy(latestRemoteVersion = latestVer)
        }
    }

    // ── Pre-Launch Preparation (Windows & Linux) ──────────────────────────────

    /**
     * Stages LeviLamina's PreLoader.dll into <versionDir>/preload/, copies bedrock_runtime_data file,
     * and symlinks/junctions/copies <versionDir>/mods <-> <versionDir>/config/md3l/levilamina/ll.mods.
     */
    fun prepareForLaunch(versionDir: File, preloadDir: File): Boolean {
        if (!isLeviLaminaEnabled(versionDir)) return false
        val preLoaderDll = findPreLoaderDll(versionDir) ?: return false

        preloadDir.mkdirs()
        preLoaderDll.copyTo(File(preloadDir, "PreLoader.dll"), overwrite = true)

        val srcRtd = runtimeDataEntry(versionDir)
        val rtdFile = when {
            srcRtd.isFile -> srcRtd
            srcRtd.isDirectory -> srcRtd.walkTopDown().firstOrNull { it.isFile && it.name.equals("bedrock_runtime_data", true) }
            else -> null
        }
        if (rtdFile != null && rtdFile.exists()) {
            val dstRtd = File(versionDir, "bedrock_runtime_data")
            if (dstRtd.isDirectory) dstRtd.deleteRecursively()
            rtdFile.copyTo(dstRtd, overwrite = true)
        }

        val targetLlMods = llModsDir(versionDir).also { it.mkdirs() }
        val gameModsLink = File(versionDir, "mods")
        linkOrMirrorModsDir(gameModsLink, targetLlMods)
        println("[MD3L-LeviLamina] 已准备 PreLoader.dll, bedrock_runtime_data 与 ll.mods 映射")
        return true
    }

    private fun findPreLoaderDll(versionDir: File): File? {
        val dir = preLoaderDir(versionDir)
        if (!dir.exists()) return null
        return dir.walkTopDown().firstOrNull {
            it.isFile && it.name.equals("PreLoader.dll", ignoreCase = true)
        }
    }

    private fun linkOrMirrorModsDir(linkPath: File, targetPath: File) {
        try {
            if (java.nio.file.Files.isSymbolicLink(linkPath.toPath())) {
                val existingTarget = runCatching { java.nio.file.Files.readSymbolicLink(linkPath.toPath()).toFile().canonicalFile }.getOrNull()
                if (existingTarget == targetPath.canonicalFile) return
                linkPath.delete()
            } else if (linkPath.exists()) {
                val isWin = System.getProperty("os.name").lowercase().contains("win")
                if (isWin && runCatching { linkPath.canonicalFile == targetPath.canonicalFile }.getOrDefault(false)) return
                linkPath.deleteRecursively()
            }

            runCatching {
                java.nio.file.Files.createSymbolicLink(linkPath.toPath(), targetPath.toPath())
                return
            }

            if (System.getProperty("os.name").lowercase().contains("win")) {
                val ok = runCatching {
                    val p = ProcessBuilder("cmd", "/c", "mklink", "/J", linkPath.absolutePath, targetPath.absolutePath)
                        .redirectErrorStream(true).start()
                    p.waitFor() == 0
                }.getOrDefault(false)
                if (ok) return
            }

            linkPath.mkdirs()
            targetPath.listFiles()?.forEach { child ->
                if (child.isDirectory && !File(child, ".md3l/disabled").exists()) {
                    copyDirectory(child, File(linkPath, child.name))
                } else if (child.isFile) {
                    child.copyTo(File(linkPath, child.name), overwrite = true)
                }
            }
        } catch (e: Throwable) {
            println("[MD3L-LeviLamina] mods 目录映射警告: ${e.message}")
        }
    }

    // ── Core Lip / Tooth Installer ────────────────────────────────────────────

    private suspend fun installPackageWithManifest(
        versionDir: File,
        tooth: String,
        version: String,
        manifest: LipManifest,
        preferredLabel: String,
        installDependencies: Boolean,
        overridePlacementsRoot: File?,
        sourceMeta: InstalledModSource?,
        visited: MutableSet<String> = mutableSetOf(),
        onProgress: ((Float, String) -> Unit)? = null,
    ) {
        val visitKey = "${tooth.lowercase()}@${preferredLabel.lowercase()}"
        if (!visited.add(visitKey)) return

        val variant = selectClientVariant(manifest, preferredLabel)
            ?: throw IOException("未在 $tooth@$version 中找到适配 win-x64 客户端的变体")

        if (installDependencies && variant.dependencies.isNotEmpty()) {
            for ((depKeyRaw, depSpec) in variant.dependencies) {
                val depHashIdx = depKeyRaw.indexOf('#')
                val depTooth = if (depHashIdx >= 0) depKeyRaw.substring(0, depHashIdx) else depKeyRaw
                val depLabel = if (depHashIdx >= 0) depKeyRaw.substring(depHashIdx + 1) else ""

                if (depTooth.equals("github.com/LiteLDev/LeviLamina", ignoreCase = true)) continue
                if (depTooth.equals(tooth, ignoreCase = true) && depLabel.equals(variant.label, ignoreCase = true)) continue

                runCatching {
                    val depVer = resolvePackageVersion(depTooth, depSpec)
                    onProgress?.invoke(0.25f, "正在安装依赖 $depTooth@$depVer...")
                    val depManifest = loadManifestForPackage(depTooth, depVer, null)
                    installPackageWithManifest(
                        versionDir = versionDir,
                        tooth = depTooth,
                        version = depVer,
                        manifest = depManifest,
                        preferredLabel = depLabel,
                        installDependencies = true,
                        overridePlacementsRoot = null,
                        sourceMeta = null,
                        visited = visited,
                        onProgress = onProgress,
                    )
                }.onFailure {
                    println("[MD3L-Lip] 依赖安装失败 ($depKeyRaw): ${it.message}")
                }
            }
        }

        val asset = variant.assets.firstOrNull { it.urls.isNotEmpty() } ?: return
        val rawUrl = asset.urls.first()
            .replace("{{tooth}}", tooth)
            .replace("{{id}}", tooth)
            .replace("{{version}}", version)

        val workDir = File(LauncherDirs.dataDir, "temp/lip_${UUID.randomUUID()}").also { it.mkdirs() }
        try {
            val zipFile = File(workDir, "pkg.zip")
            onProgress?.invoke(0.45f, "正在下载 ${tooth.substringAfterLast('/')} ($version)...")
            GithubMirrorDownloader.downloadFile(rawUrl, zipFile, expectedMagic = "PK") { prog ->
                val frac = if (prog.totalBytes > 0) {
                    0.45f + (prog.downloadedBytes.toFloat() / prog.totalBytes).coerceIn(0f, 1f) * 0.38f
                } else 0.6f
                val spd = if (prog.speedBytesPerSec > 0) " · ${"%.1f".format(prog.speedBytesPerSec / 1024.0)} KB/s" else ""
                onProgress?.invoke(frac, "下载中 ${prog.downloadedBytes / 1024} KB$spd...")
            }

            onProgress?.invoke(0.86f, "正在解压并部署模组文件...")
            val extractDir = File(workDir, "extracted").also { it.mkdirs() }
            unzipSafely(zipFile, extractDir)

            if (asset.type.equals("mcmod", ignoreCase = true)) {
                val modRoot = resolveMcmodRoot(extractDir)
                val manifestName = readManifestName(File(modRoot, "manifest.json"))
                val folderName = sanitizeFolderName(manifestName ?: tooth.substringAfterLast('/'))
                val targetFolder = File(overridePlacementsRoot ?: llModsDir(versionDir), folderName)
                copyDirectory(modRoot, targetFolder)
                if (sourceMeta != null) {
                    writeMd3lMetadata(targetFolder, sourceMeta)
                }
            } else {
                val embeddedVariant = tryLoadEmbeddedVariant(extractDir, preferredLabel) ?: variant
                val baseDestRoot = overridePlacementsRoot ?: llModsDir(versionDir)
                val placedDirs = linkedSetOf<File>()

                if (embeddedVariant.assets.isNotEmpty() && embeddedVariant.assets.any { it.placements.isNotEmpty() }) {
                    for (a in embeddedVariant.assets) {
                        for (p in a.placements) {
                            val placed = applyPlacement(extractDir, baseDestRoot, p)
                            if (placed != null) placedDirs += placed
                        }
                    }
                } else {
                    for (p in asset.placements) {
                        val placed = applyPlacement(extractDir, baseDestRoot, p)
                        if (placed != null) placedDirs += placed
                    }
                }

                if (sourceMeta != null && overridePlacementsRoot == null) {
                    val modFolder = placedDirs.firstOrNull { it.parentFile?.canonicalFile == llModsDir(versionDir).canonicalFile }
                        ?: llModsDir(versionDir).listFiles()?.firstOrNull { it.isDirectory && it.name.equals(sourceMeta.name, true) }
                    if (modFolder != null) {
                        writeMd3lMetadata(modFolder, sourceMeta)
                    }
                }
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun writeMd3lMetadata(modFolder: File, meta: InstalledModSource) {
        val md3lDir = File(modFolder, ".md3l").also { it.mkdirs() }
        File(md3lDir, "source.json").writeText(json.encodeToString(meta), Charsets.UTF_8)
        if (meta.logoUrl.isNotBlank()) {
            runCatching {
                val iconBytes = GithubMirrorDownloader.downloadBytes(meta.logoUrl, timeoutSec = 10)
                if (iconBytes.size > 64) {
                    File(md3lDir, "icon.png").writeBytes(iconBytes)
                }
            }
        }
    }

    private fun applyPlacement(extractDir: File, baseDestRoot: File, placement: LipPlacement): File? {
        val cleanSrc = placement.src.trim().trimStart('/', '\\')
        val cleanDest = placement.dest.trim().trimStart('/', '\\')
            .removePrefix("plugins/").removePrefix("mods/")

        val srcFile = if (cleanSrc.isEmpty() || cleanSrc == "." || cleanSrc == "*") extractDir else File(extractDir, cleanSrc)
        if (!srcFile.exists()) return null

        val destFile = if (cleanDest.isEmpty() || cleanDest == ".") {
            if (srcFile.isDirectory) baseDestRoot else File(baseDestRoot, srcFile.name)
        } else {
            File(baseDestRoot, cleanDest)
        }

        if (srcFile.isDirectory) {
            copyDirectory(srcFile, destFile)
            return destFile
        } else {
            destFile.parentFile?.mkdirs()
            srcFile.copyTo(destFile, overwrite = true)
            return destFile.parentFile
        }
    }

    private fun selectClientVariant(manifest: LipManifest, preferredLabel: String): LipVariant? {
        if (manifest.variants.isEmpty()) return null
        if (preferredLabel.isNotBlank()) {
            manifest.variants.firstOrNull { it.label.equals(preferredLabel, ignoreCase = true) }?.let { return it }
        }
        // New lip.toml uses side = "client" & label = ""; legacy tooth.json uses label = "client"
        manifest.variants.firstOrNull { v ->
            (v.side.equals("client", ignoreCase = true) || v.label.equals("client", ignoreCase = true)) &&
                (v.platform.equals("win-x64", ignoreCase = true) || v.platform.isBlank())
        }?.let { return it }

        val platformPriority = listOf("win-x64", "win64", "windows-x64", "windows", "")
        for (plat in platformPriority) {
            val hit = manifest.variants.firstOrNull { v ->
                val vp = v.platform.lowercase()
                val vs = v.side.lowercase()
                !vs.contains("server") && !v.label.contains("server", ignoreCase = true) &&
                    ((plat.isEmpty() && vp.isEmpty()) || vp == plat)
            }
            if (hit != null) return hit
        }
        return manifest.variants.firstOrNull { !it.label.contains("server", ignoreCase = true) && !it.side.equals("server", ignoreCase = true) }
            ?: manifest.variants.first()
    }

    private suspend fun resolvePackageVersion(tooth: String, spec: String): String {
        val cleanSpec = spec.trim()
        if (cleanSpec.isBlank() || cleanSpec == "*") {
            val detail = runCatching { fetchModDetail(tooth) }.getOrNull()
            if (detail != null && detail.versions.isNotEmpty()) {
                return detail.versions.first().version.removePrefix("v")
            }
        }
        val detail = runCatching { fetchModDetail(tooth) }.getOrNull()
        val candidates = detail?.versions?.map { it.version.removePrefix("v") } ?: emptyList()
        if (candidates.isNotEmpty()) {
            selectBestMatchingVersion(candidates, cleanSpec)?.let { return it }
        }

        val repoPath = tooth.removePrefix("github.com/").trim('/')
        if ('/' in repoPath) {
            val tagsJson = runCatching {
                GithubMirrorDownloader.fetchText("https://api.github.com/repos/$repoPath/tags?per_page=100", timeoutSec = 12)
            }.getOrNull()
            if (!tagsJson.isNullOrBlank()) {
                val tags = json.parseToJsonElement(tagsJson).jsonArray
                    .mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull?.removePrefix("v") }
                selectBestMatchingVersion(tags, cleanSpec)?.let { return it }
            }
        }

        return cleanSpec.removePrefix("^").removePrefix("~").removePrefix("v")
    }

    private fun selectBestMatchingVersion(candidates: List<String>, spec: String): String? {
        if (candidates.isEmpty()) return null
        val sorted = candidates.sortedWith { a, b -> compareSemver(b, a) }
        val trimmed = spec.trim().removePrefix("v")
        if (trimmed.isEmpty() || trimmed == "*") return sorted.firstOrNull()

        return sorted.firstOrNull { ver -> matchesConstraint(ver, trimmed) }
    }

    private fun matchesConstraint(ver: String, constraintExpr: String): Boolean {
        val tokens = constraintExpr.split(Regex("""\s+""")).filter { it.isNotBlank() }
        for (tok in tokens) {
            when {
                tok.endsWith(".*") -> {
                    val prefix = tok.removeSuffix(".*")
                    if (!ver.startsWith("$prefix.") && ver != prefix) return false
                }
                tok.startsWith(">=") -> if (compareSemver(ver, tok.drop(2)) < 0) return false
                tok.startsWith("<=") -> if (compareSemver(ver, tok.drop(2)) > 0) return false
                tok.startsWith(">") -> if (compareSemver(ver, tok.drop(1)) <= 0) return false
                tok.startsWith("<") -> if (compareSemver(ver, tok.drop(1)) >= 0) return false
                tok.startsWith("^") -> {
                    val base = tok.drop(1)
                    val baseMajor = base.substringBefore('.').toIntOrNull() ?: 0
                    val verMajor = ver.substringBefore('.').toIntOrNull() ?: 0
                    if (verMajor != baseMajor || compareSemver(ver, base) < 0) return false
                }
                tok.startsWith("~") -> {
                    val base = tok.drop(1)
                    val bp = base.split('.')
                    val vp = ver.split('.')
                    if (bp.getOrNull(0) != vp.getOrNull(0) || bp.getOrNull(1) != vp.getOrNull(1)) return false
                    if (compareSemver(ver, base) < 0) return false
                }
                else -> if (compareSemver(ver, tok) != 0) return false
            }
        }
        return true
    }

    private suspend fun loadManifestForPackage(tooth: String, version: String, manifestUrl: String?): LipManifest {
        val repoPath = tooth.removePrefix("github.com/").trim('/')
        val candidateUrls = buildList {
            if (!manifestUrl.isNullOrBlank()) {
                add(manifestUrl.replace("/blob/", "/raw/"))
            }
            if ('/' in repoPath) {
                add("https://github.com/$repoPath/raw/v$version/lip.toml")
                add("https://github.com/$repoPath/raw/v$version/tooth.json")
                add("https://github.com/$repoPath/raw/$version/lip.toml")
                add("https://github.com/$repoPath/raw/$version/tooth.json")
            }
        }.distinct()

        val (_, text) = GithubMirrorDownloader.raceFirstText(candidateUrls, timeoutSec = 10)
        return parseLipOrToothManifest(text)
    }

    private fun tryLoadEmbeddedVariant(extractDir: File, preferredLabel: String): LipVariant? {
        val toml = File(extractDir, "lip.toml").takeIf { it.isFile }
        val tooth = File(extractDir, "tooth.json").takeIf { it.isFile }
        val text = toml?.readText(Charsets.UTF_8) ?: tooth?.readText(Charsets.UTF_8) ?: return null
        val manifest = runCatching { parseLipOrToothManifest(text) }.getOrNull() ?: return null
        return selectClientVariant(manifest, preferredLabel)
    }

    fun parseLipOrToothManifest(raw: String): LipManifest {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("{")) {
            return parseToothJson(trimmed)
        }
        return parseLipToml(raw)
    }

    private fun parseToothJson(raw: String): LipManifest {
        val obj = json.parseToJsonElement(raw).jsonObject
        val ver = obj["version"]?.jsonPrimitive?.contentOrNull ?: ""
        val name = obj["info"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull ?: ""
        val variantsArr = obj["variants"] as? JsonArray ?: return LipManifest(ver, name, emptyList())
        val variants = variantsArr.mapNotNull { ve ->
            val vo = ve.jsonObject
            val label = vo["label"]?.jsonPrimitive?.contentOrNull ?: ""
            val side = vo["side"]?.jsonPrimitive?.contentOrNull ?: ""
            val platform = vo["platform"]?.jsonPrimitive?.contentOrNull ?: ""
            val deps = (vo["dependencies"] as? JsonObject)?.mapNotNull { (k, v) ->
                v.jsonPrimitive.contentOrNull?.let { k to it }
            }?.toMap() ?: emptyMap()
            val assets = (vo["assets"] as? JsonArray)?.mapNotNull { ae ->
                val ao = ae.jsonObject
                val type = ao["type"]?.jsonPrimitive?.contentOrNull ?: ""
                val urls = (ao["urls"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
                val placements = (ao["placements"] as? JsonArray)?.mapNotNull { pe ->
                    val po = pe.jsonObject
                    LipPlacement(
                        type = po["type"]?.jsonPrimitive?.contentOrNull ?: "dir",
                        src = po["src"]?.jsonPrimitive?.contentOrNull ?: "",
                        dest = po["dest"]?.jsonPrimitive?.contentOrNull ?: "",
                    )
                } ?: emptyList()
                LipAsset(type, urls, placements)
            } ?: emptyList()
            LipVariant(label, side, platform, deps, assets)
        }
        return LipManifest(ver, name, variants)
    }

    private fun parseLipToml(raw: String): LipManifest {
        var manifestVersion = ""
        var manifestName = ""
        val variants = mutableListOf<LipVariant>()

        class MutablePlacement(var type: String = "dir", var src: String = "", var dest: String = "")
        class MutableAsset(var type: String = "", val urls: MutableList<String> = mutableListOf(), val placements: MutableList<MutablePlacement> = mutableListOf())
        class MutableVariant(var label: String = "", var side: String = "", var platform: String = "", val deps: MutableMap<String, String> = mutableMapOf(), val assets: MutableList<MutableAsset> = mutableListOf())

        val mVariants = mutableListOf<MutableVariant>()
        var currentSection = ""

        val lines = raw.lines()
        var idx = 0
        while (idx < lines.size) {
            var line = lines[idx].trim()
            idx++
            if (line.isEmpty() || line.startsWith("#")) continue

            while (line.contains("[") && !line.startsWith("[") &&
                line.count { it == '[' } > line.count { it == ']' } && idx < lines.size
            ) {
                line += " " + lines[idx].trim()
                idx++
            }

            if (line.startsWith("[[") && line.endsWith("]]")) {
                val sec = line.removePrefix("[[").removeSuffix("]]").trim()
                currentSection = sec
                when (sec) {
                    "variants" -> mVariants += MutableVariant()
                    "variants.assets" -> {
                        val v = mVariants.lastOrNull() ?: MutableVariant().also { mVariants += it }
                        v.assets += MutableAsset()
                    }
                    "variants.assets.placements" -> {
                        val v = mVariants.lastOrNull() ?: MutableVariant().also { mVariants += it }
                        val a = v.assets.lastOrNull() ?: MutableAsset().also { v.assets += it }
                        a.placements += MutablePlacement()
                    }
                }
                continue
            }
            if (line.startsWith("[") && line.endsWith("]")) {
                currentSection = line.removePrefix("[").removeSuffix("]").trim()
                if (currentSection.startsWith("variants.") && mVariants.isEmpty()) {
                    mVariants += MutableVariant()
                }
                continue
            }

            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val rawKey = line.substring(0, eq).trim().trim('"', '\'')
            var rawVal = line.substring(eq + 1).trim()
            if (!rawVal.startsWith("\"") && !rawVal.startsWith("[")) {
                rawVal = rawVal.substringBefore('#').trim()
            }

            fun unquote(s: String): String = s.trim().removeSurrounding("\"").removeSurrounding("'")
            fun parseArray(s: String): List<String> =
                Regex(""""([^"]*)"""").findAll(s).map { it.groupValues[1] }.toList()

            when (currentSection) {
                "" -> when (rawKey) {
                    "version" -> manifestVersion = unquote(rawVal)
                    "name" -> manifestName = unquote(rawVal)
                }
                "info" -> if (rawKey == "name") manifestName = unquote(rawVal)
                "variants" -> {
                    val v = mVariants.lastOrNull() ?: continue
                    when (rawKey) {
                        "label" -> v.label = unquote(rawVal)
                        "side" -> v.side = unquote(rawVal)
                        "platform" -> v.platform = unquote(rawVal)
                    }
                }
                "variants.dependencies" -> {
                    val v = mVariants.lastOrNull() ?: continue
                    v.deps[rawKey] = unquote(rawVal)
                }
                "variants.assets" -> {
                    val a = mVariants.lastOrNull()?.assets?.lastOrNull() ?: continue
                    when (rawKey) {
                        "type" -> a.type = unquote(rawVal)
                        "urls" -> a.urls += parseArray(rawVal)
                    }
                }
                "variants.assets.placements" -> {
                    val p = mVariants.lastOrNull()?.assets?.lastOrNull()?.placements?.lastOrNull() ?: continue
                    when (rawKey) {
                        "type" -> p.type = unquote(rawVal)
                        "src" -> p.src = unquote(rawVal)
                        "dest" -> p.dest = unquote(rawVal)
                    }
                }
            }
        }

        for (mv in mVariants) {
            variants += LipVariant(
                label = mv.label,
                side = mv.side,
                platform = mv.platform,
                dependencies = mv.deps.toMap(),
                assets = mv.assets.map { ma ->
                    LipAsset(
                        type = ma.type,
                        urls = ma.urls.toList(),
                        placements = ma.placements.map { mp -> LipPlacement(mp.type, mp.src, mp.dest) },
                    )
                },
            )
        }
        return LipManifest(manifestVersion, manifestName, variants)
    }

    private fun resolveMcmodRoot(extractDir: File): File {
        if (File(extractDir, "manifest.json").isFile) return extractDir
        val topDirs = extractDir.listFiles { f -> f.isDirectory } ?: emptyArray()
        if (topDirs.size == 1 && File(topDirs[0], "manifest.json").isFile) {
            return topDirs[0]
        }
        return extractDir.walkTopDown().firstOrNull { it.isFile && it.name.equals("manifest.json", true) }?.parentFile
            ?: extractDir
    }

    private fun readManifestName(manifestFile: File): String? {
        if (!manifestFile.isFile) return null
        return runCatching {
            json.parseToJsonElement(manifestFile.readText(Charsets.UTF_8)).jsonObject["name"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun sanitizeFolderName(raw: String?): String {
        val clean = raw?.trim()?.replace(Regex("""[\\/:*?"<>|]"""), "_") ?: ""
        return clean.ifBlank { "ImportedMod" }
    }

    private fun unzipSafely(zipFile: File, destDir: File) {
        ZipFile(zipFile).use { zip ->
            val destCanonical = destDir.canonicalPath
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val outFile = File(destDir, entry.name)
                if (!outFile.canonicalPath.startsWith(destCanonical)) continue
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        outFile.outputStream().use { output -> input.copyTo(output, 65536) }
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

    fun compareSemver(a: String, b: String): Int {
        val pa = a.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val len = maxOf(pa.size, pb.size)
        for (i in 0 until len) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }
}
