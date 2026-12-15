package launcher.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object McAppxClient {

    private val V2_SOURCES = listOf(
        "https://data.mcappx.com/v2/bedrock.json",
        "https://raw.giteeusercontent.com/minecraftyjq/bedrock-version-db/raw/main/data/bedrock.json",
        "https://mcappx.52caecb8.er.aliyun-esa.net",
        "https://mcappx.chlna6666.com",
        "https://api.chlna6666.com/api/v1/bedrock/mcappx",
    )
    private const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L

    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var memoryCache: List<BedrockVersion> = emptyList()

    data class BedrockVersion(
        val version: String,
        val downloadUrl: String = "",
        val fileName: String = "",
        val arch: String = "x64",
        val isPreview: Boolean = false,
        val fileSize: Long = -1L,
        val detailPath: String = "",
        val metaData: List<String> = emptyList(),
        val md5: String = "",
    )

    private fun cacheFile(): File {
        val dir = File(LauncherDirs.dataDir, "cache")
        dir.mkdirs()
        return File(dir, "bedrock_mcappx_cache.json")
    }

    private fun isGdkVersion(version: String): Boolean {
        val threshold = listOf(1, 21, 120, 21)
        val parts = version.trim().split(".").mapNotNull { it.toIntOrNull() }
        if (parts.isEmpty()) return false
        val len = maxOf(parts.size, threshold.size)
        for (i in 0 until len) {
            val a = parts.getOrElse(i) { 0 }
            val b = threshold.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return true
    }

    suspend fun fetchVersions(forceRefresh: Boolean = false): List<BedrockVersion> = withContext(Dispatchers.IO) {
        if (!forceRefresh && memoryCache.isNotEmpty()) {
            return@withContext memoryCache
        }

        val cache = cacheFile()
        if (!forceRefresh && cache.exists() && cache.length() > 100 &&
            (System.currentTimeMillis() - cache.lastModified() < CACHE_TTL_MS)
        ) {
            val cached = runCatching { parseV2Json(cache.readText(Charsets.UTF_8)) }.getOrNull()
            if (!cached.isNullOrEmpty()) {
                memoryCache = cached
                println("[MCAPPX] 命中本地 GDK 版本缓存 (${cached.size} 个版本)")
                return@withContext cached
            }
        }

        val raced = raceSources()
        if (raced != null) {
            val (sourceUrl, body, parsed) = raced
            runCatching { cache.writeText(body, Charsets.UTF_8) }
            memoryCache = parsed
            println("[MCAPPX] 并发竞速加载 GDK 版本成功 (${parsed.size} 个版本) from $sourceUrl")
            return@withContext parsed
        }

        if (cache.exists() && cache.length() > 100) {
            val stale = runCatching { parseV2Json(cache.readText(Charsets.UTF_8)) }.getOrNull()
            if (!stale.isNullOrEmpty()) {
                memoryCache = stale
                println("[MCAPPX] 网络不可用，使用本地 GDK 历史缓存 (${stale.size} 个版本)")
                return@withContext stale
            }
        }

        emptyList()
    }

    private fun raceSources(): Triple<String, String, List<BedrockVersion>>? {
        val pool = Executors.newFixedThreadPool(V2_SOURCES.size) { r ->
            Thread(r, "md3l-mcappx-race").apply { isDaemon = true }
        }
        return try {
            val tasks = V2_SOURCES.map { url ->
                Callable<Triple<String, String, List<BedrockVersion>>> {
                    val body = BedrockAdaptiveDownloader.fetchText(
                        url = url,
                        timeoutSec = 12,
                        headers = mapOf("User-Agent" to "mcappx_developer")
                    )
                    val parsed = parseV2Json(body)
                    if (parsed.isEmpty()) throw RuntimeException("Empty version list from $url")
                    Triple(url, body, parsed)
                }
            }
            pool.invokeAny(tasks, 15, TimeUnit.SECONDS)
        } catch (_: Exception) {
            null
        } finally {
            pool.shutdownNow()
        }
    }

    suspend fun resolveDownloadUrl(version: BedrockVersion): BedrockVersion = withContext(Dispatchers.IO) {
        if (version.downloadUrl.isNotBlank()) return@withContext version

        val meta = version.metaData.lastOrNull { it.startsWith("http") && ".msixvc" in it.lowercase() }
            ?: version.metaData.lastOrNull { it.startsWith("http") }
        if (meta != null) {
            val fileName = "Minecraft-Bedrock-${version.version}-x64.msixvc"
            return@withContext version.copy(downloadUrl = meta, fileName = fileName)
        }

        throw RuntimeException("版本 ${version.version} 无有效 GDK/MSIXVC 下载链接（UWP 版本已移除）")
    }

    fun toDownloadEntry(version: BedrockVersion): BedrockVersionCatalog.BedrockVersionEntry {
        return BedrockVersionCatalog.BedrockVersionEntry(
            version = version.version,
            downloadUrl = version.downloadUrl,
            fileName = version.fileName,
            fileSize = version.fileSize,
            arch = version.arch,
        )
    }

    private fun parseV2Json(body: String): List<BedrockVersion> {
        val root = json.parseToJsonElement(body).jsonObject
        val versionsObj = root.entries
            .firstOrNull { it.key != "CreationTime" && it.value is JsonObject }
            ?.value?.jsonObject ?: return emptyList()

        val result = mutableListOf<BedrockVersion>()
        for ((versionId, buildElem) in versionsObj) {
            val build = buildElem.jsonObject
            val gameType = build["Type"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: "release"
            val isPreview = gameType == "preview" || gameType == "beta"

            val variations = build["Variations"]?.jsonArray ?: continue
            for (varElem in variations) {
                val varObj = varElem.jsonObject
                val arch = varObj["Arch"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: "x64"
                if (arch != "x64") continue

                val metaData = varObj["MetaData"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    ?: emptyList()
                val hasMsixvc = metaData.any { it.startsWith("http") && ".msixvc" in it.lowercase() }
                if (!hasMsixvc && !isGdkVersion(versionId)) continue
                if (metaData.none { it.startsWith("http") }) continue

                val md5 = varObj["MD5"]?.jsonPrimitive?.contentOrNull ?: ""

                result += BedrockVersion(
                    version = versionId,
                    arch = "x64",
                    isPreview = isPreview,
                    metaData = metaData,
                    md5 = md5,
                )
            }
        }

        return result
            .distinctBy { "${it.version}_${it.isPreview}" }
            .sortedWith(
                compareByDescending<BedrockVersion> { versionSortKey(it.version) }
                    .thenBy { it.isPreview }
            )
    }

    private fun versionSortKey(version: String): String =
        version.split(".").joinToString(".") { it.toIntOrNull()?.toString()?.padStart(6, '0') ?: it }
}
