package launcher.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object WUDownloadClient {

    data class WUVersion(
        val name: String,
        val uuid: String,
        val type: Int,
        val packageType: String,
        val downloadUrls: List<String> = emptyList(),
        val md5: String = "",
        val metaData: List<String> = emptyList(),
    ) {
        val typeName: String get() = when (type) {
            0 -> "Release"
            1, 2 -> "Preview"
            else -> "Unknown"
        }
        val isRelease: Boolean get() = type == 0
        val isPreview: Boolean get() = type != 0
        val isGdk: Boolean get() = packageType.startsWith("GDK", ignoreCase = true) || isGdkByVersion
        val isUwp: Boolean get() = !isGdk
        /** 版本号 >= 1.21.120.21 判定为 GDK */
        val isGdkByVersion: Boolean get() {
            val threshold = listOf(1, 21, 120, 21)
            val parts = name.trim().split(".").mapNotNull { it.toIntOrNull() }
            if (parts.isEmpty()) return false
            val len = maxOf(parts.size, threshold.size)
            for (i in 0 until len) {
                val a = parts.getOrElse(i) { 0 }
                val b = threshold.getOrElse(i) { 0 }
                if (a != b) return a > b
            }
            return true
        }
        val displayLabel: String get() = "$typeName · GDK / MSIXVC"
    }

    private val LEVI_GDK_URLS = listOf(
        "https://raw.githubusercontent.com/LiteLDev/minecraft-windows-gdk-version-db/main/historical_versions.json",
        "https://cdn.jsdelivr.net/gh/LiteLDev/minecraft-windows-gdk-version-db@main/historical_versions.json",
    )

    private val GDK_VERSION_URLS = listOf(
        "https://raw.githubusercontent.com/MinecraftBedrockArchiver/GdkLinks/refs/heads/master/urls.min.json",
        "https://cdn.jsdelivr.net/gh/MinecraftBedrockArchiver/GdkLinks@master/urls.min.json",
        "https://github.bibk.top/MinecraftBedrockArchiver/GdkLinks/raw/refs/heads/master/urls.min.json",
    )

    private const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L

    @Volatile
    private var cachedList: List<WUVersion> = emptyList()
    @Volatile
    private var networkRefreshedAt = 0L

    var onVersionsUpdated: ((List<WUVersion>) -> Unit)? = null

    private fun cacheDir(): File {
        val dir = File(LauncherDirs.dataDir, "cache")
        dir.mkdirs()
        return dir
    }

    private fun isCacheFresh(): Boolean {
        val dir = cacheDir()
        val files = listOf(
            File(dir, "bedrock_gdk_primary.json"),
            File(dir, "gdk_versions.json"),
        )
        val now = System.currentTimeMillis()
        return files.any { it.exists() && it.length() > 100 && now - it.lastModified() < CACHE_TTL_MS }
    }

    suspend fun fetchVersions(forceNetwork: Boolean = false): List<WUVersion> = withContext(Dispatchers.IO) {
        // Delete obsolete UWP cache if present
        runCatching { File(cacheDir(), "wu_versions.json").delete() }

        val now = System.currentTimeMillis()
        if (!forceNetwork && cachedList.isNotEmpty() && now - networkRefreshedAt < CACHE_TTL_MS) {
            return@withContext cachedList
        }

        if (!forceNetwork && isCacheFresh()) {
            val local = loadLocal()
            if (local.isNotEmpty()) {
                cachedList = local
                networkRefreshedAt = now
                return@withContext local
            }
        }

        if (forceNetwork) {
            val strict = refreshFromNetwork(strict = true, forceMcAppx = true)
            if (strict.isEmpty()) {
                throw RuntimeException("网络 GDK 版本库刷新失败，请检查网络后重试")
            }
            return@withContext strict
        }

        val network = runCatching { refreshFromNetwork(strict = false, forceMcAppx = false) }.getOrDefault(emptyList())
        if (network.isNotEmpty()) return@withContext network

        val local = loadLocal()
        if (local.isNotEmpty()) {
            cachedList = local
            return@withContext local
        }

        if (cachedList.isNotEmpty()) return@withContext cachedList
        throw RuntimeException("GDK 版本库为空")
    }

    private fun loadLocal(): List<WUVersion> {
        val dir = cacheDir()
        val gdkCache = File(dir, "gdk_versions.json")
        val leviCache = File(dir, "bedrock_gdk_primary.json")
        val result = mutableListOf<WUVersion>()
        val seen = mutableSetOf<String>()

        if (leviCache.exists() && leviCache.length() > 50) {
            for (version in parseLeviVersions(leviCache.readText(Charsets.UTF_8))) {
                if (seen.add("${version.name}_${version.type}")) result += version
            }
        }

        val gdkCandidates = listOfNotNull(
            if (gdkCache.exists() && gdkCache.length() > 50) gdkCache.readText(Charsets.UTF_8) else null,
            WUDownloadClient::class.java.getResourceAsStream("/gdk_versions.json")?.bufferedReader()?.readText(),
        )
        for (json in gdkCandidates) {
            for (version in parseGdkVersions(json)) {
                if (seen.add("${version.name}_${version.type}")) result += version
            }
        }

        return finalizeGdkOnly(result)
    }

    private suspend fun refreshFromNetwork(strict: Boolean, forceMcAppx: Boolean): List<WUVersion> = coroutineScope {
        val dir = cacheDir()
        val result = if (strict) mutableListOf() else loadLocal().toMutableList()
        val seen = result.mapTo(mutableSetOf()) { "${it.name}_${it.type}" }

        val leviJob = async(Dispatchers.IO) { raceFirstValid(LEVI_GDK_URLS) }
        val gdkJob = async(Dispatchers.IO) { raceFirstValid(GDK_VERSION_URLS) }
        val mcAppxJob = async(Dispatchers.IO) { runCatching { McAppxClient.fetchVersions(forceRefresh = forceMcAppx) }.getOrDefault(emptyList()) }

        val leviText = leviJob.await()
        if (leviText != null) {
            val list = parseLeviVersions(leviText)
            if (list.isNotEmpty()) {
                runCatching { File(dir, "bedrock_gdk_primary.json").writeText(leviText, Charsets.UTF_8) }
                for (version in list) if (seen.add("${version.name}_${version.type}")) result += version
            }
        }

        val gdkText = gdkJob.await()
        if (gdkText != null) {
            val list = parseGdkVersions(gdkText)
            if (list.isNotEmpty()) {
                runCatching { File(dir, "gdk_versions.json").writeText(gdkText, Charsets.UTF_8) }
                for (version in list) if (seen.add("${version.name}_${version.type}")) result += version
            }
        }

        val mcAppx = mcAppxJob.await()
        val md5ByKey = HashMap<String, McAppxClient.BedrockVersion>(mcAppx.size)
        for (entry in mcAppx) {
            val urls = entry.metaData.filter { it.startsWith("http") }
            if (urls.isEmpty()) continue
            val key = "${entry.version}_${entry.isPreview}"
            md5ByKey[key] = entry
            val synthetic = WUVersion(
                name = entry.version,
                uuid = "",
                type = if (entry.isPreview) 2 else 0,
                packageType = "GDK",
                downloadUrls = urls,
                md5 = entry.md5,
                metaData = entry.metaData,
            )
            if (seen.add("${synthetic.name}_${synthetic.type}")) result += synthetic
        }

        val enriched = result.map { ver ->
            val match = md5ByKey["${ver.name}_${ver.isPreview}"] ?: md5ByKey["${ver.name}_false"]
            if (match != null && ver.md5.isBlank()) {
                val mergedUrls = (ver.downloadUrls + match.metaData.filter { it.startsWith("http") }).distinct()
                ver.copy(downloadUrls = mergedUrls, md5 = match.md5, metaData = match.metaData)
            } else {
                ver
            }
        }

        if (enriched.isNotEmpty()) {
            cachedList = finalizeGdkOnly(enriched)
            networkRefreshedAt = System.currentTimeMillis()
            onVersionsUpdated?.invoke(cachedList)
        }
        cachedList
    }

    private fun finalizeGdkOnly(list: List<WUVersion>): List<WUVersion> {
        return list
            .filter { it.isGdk && it.name.startsWith("1.") }
            .distinctBy { "${it.name}_${it.packageType}" }
            .sortedWith(compareByDescending<WUVersion> { versionSortKey(it.name) }.thenBy { it.type })
    }

    private fun raceFirstValid(urls: List<String>): String? {
        val candidates = urls.flatMap { GithubMirrorDownloader.buildCandidateUrls(it) }.distinct()
        val pool = Executors.newFixedThreadPool(minOf(6, maxOf(2, candidates.size))) { r ->
            Thread(r, "md3l-vdb-race").apply { isDaemon = true }
        }
        return try {
            val tasks = candidates.map { u ->
                Callable<String> {
                    val text = BedrockAdaptiveDownloader.fetchText(u, timeoutSec = 15)
                    val head = text.trimStart().take(32).lowercase()
                    if (text.length <= 50 || head.startsWith("<!doctype") || head.startsWith("<html")) {
                        throw RuntimeException("Invalid payload from $u")
                    }
                    text
                }
            }
            pool.invokeAny(tasks, 18, TimeUnit.SECONDS)
        } catch (_: Exception) {
            null
        } finally {
            pool.shutdownNow()
        }
    }

    private fun parseLeviVersions(json: String): List<WUVersion> {
        val result = mutableListOf<WUVersion>()
        fun parseSection(sectionKey: String, type: Int) {
            val sectionStart = json.indexOf("\"$sectionKey\"")
            if (sectionStart < 0) return
            val arrStart = json.indexOf('[', sectionStart)
            if (arrStart < 0) return
            var depth = 0
            var end = arrStart
            while (end < json.length) {
                when (json[end]) {
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) break
                    }
                }
                end++
            }
            val section = json.substring(arrStart + 1, end)
            val objRegex = Regex("""\{[^{}]*"version"\s*:\s*"([^"]+)"[^{}]*"urls"\s*:\s*\[(.*?)]""", RegexOption.DOT_MATCHES_ALL)
            for (m in objRegex.findAll(section)) {
                val rawVersion = m.groupValues[1]
                val name = rawVersion.removePrefix("Release ").removePrefix("Preview ").trim()
                if (name.isBlank()) continue
                val urls = Regex(""""(https?://[^"]+)"""").findAll(m.groupValues[2]).map { it.groupValues[1] }.toList()
                val pkgType = if (type == 2) "GDK_Preview" else "GDK"
                result += WUVersion(name, "", type, pkgType, urls)
            }
        }
        parseSection("releaseVersions", 0)
        parseSection("previewVersions", 2)
        return result.distinctBy { "${it.name}_${it.packageType}" }
            .sortedByDescending { versionSortKey(it.name) }
    }

    private fun parseGdkVersions(json: String): List<WUVersion> {
        val result = mutableListOf<WUVersion>()

        fun parseSection(section: String, type: Int) {
            val sectionStart = json.indexOf("\"$section\"")
            if (sectionStart < 0) return
            val objectStart = json.indexOf('{', sectionStart)
            if (objectStart < 0) return
            var depth = 0
            var end = objectStart
            while (end < json.length) {
                when (json[end]) {
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) break
                    }
                }
                end++
            }
            if (end <= objectStart) return
            val content = json.substring(objectStart + 1, end)
            val entryRegex = Regex(""""([^"]+)"\s*:\s*\[(.*?)]""", RegexOption.DOT_MATCHES_ALL)
            for (match in entryRegex.findAll(content)) {
                val versionName = match.groupValues[1]
                val urls = Regex(""""(https?://[^"]+)"""").findAll(match.groupValues[2]).map { it.groupValues[1] }.toList()
                val pkgType = if (type == 2) "GDK_Preview" else "GDK"
                if (urls.isNotEmpty()) result += WUVersion(versionName, "", type, pkgType, urls)
            }
        }

        parseSection("release", 0)
        parseSection("preview", 2)
        return result.distinctBy { "${it.name}_${it.packageType}" }
            .sortedByDescending { versionSortKey(it.name) }
    }

    private fun versionSortKey(version: String): String {
        return version.split(".").joinToString(".") { it.toIntOrNull()?.toString()?.padStart(6, '0') ?: it }
    }

    suspend fun downloadFile(
        url: String,
        dest: File,
        expectedSize: Long = -1L,
        onProgress: (downloaded: Long, total: Long, speedBps: Long) -> Unit,
    ): Boolean = downloadCandidates(
        urls = listOf(url),
        dest = dest,
        expectedSize = expectedSize,
        expectedMd5 = null,
        onProgress = onProgress,
    )

    suspend fun downloadCandidates(
        urls: List<String>,
        dest: File,
        @Suppress("UNUSED_PARAMETER") expectedSize: Long = -1L,
        expectedMd5: String? = null,
        preservePartOnCancel: Boolean = true,
        isExternalCancelled: () -> Boolean = { false },
        onProgress: (downloaded: Long, total: Long, speedBps: Long) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            BedrockAdaptiveDownloader.downloadFromCandidates(
                candidateUrls = urls,
                destFile = dest,
                options = BedrockAdaptiveDownloader.AdaptiveDownloadOptions(
                    initialThreads = 4,
                    minThreads = 2,
                    maxThreads = 16,
                    userAgent = "Windows-Update-Agent/10.0",
                ),
                expectedMd5 = expectedMd5,
                preservePartOnCancel = preservePartOnCancel,
                isCancelled = { !coroutineContext[kotlinx.coroutines.Job]!!.isActive || isExternalCancelled() },
                onProgress = { prog ->
                    onProgress(prog.downloadedBytes, prog.totalBytes, prog.speedBytesPerSec)
                },
            )
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isExternalCancelled()) throw kotlinx.coroutines.CancellationException("下载已暂停或取消")
            println("[GDK-DL] 下载失败: ${e.message}")
            false
        }
    }
}
