package launcher.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.awt.Desktop
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

// Minecraft Bedrock GDK CIK 密钥（从 Minecraft_MCWIN_GamePass_XboxLive 的 CIK 文件提取）
const val GDK_CIK_GUID = "91e7b9bd7cc93437e1a8bc602552df06"
const val GDK_CIK_KEY = "C9A969FBFCBBF5F46D71250AF226CF6AC7D15C25F9546344549391D16857391F"

object BedrockDownloadManager {

    enum class WUDownloadSource(val label: String) {
        Auto("自动选择（推荐）"),
        XboxCnAssets1("assets1.xboxlive.cn"),
        XboxCnAssets2("assets2.xboxlive.cn"),
        XboxComAssets1("assets1.xboxlive.com"),
        XboxComAssets2("assets2.xboxlive.com"),
        XboxComXvcf1("xvcf1.xboxlive.com"),
        XboxComXvcf2("xvcf2.xboxlive.com"),
        XboxCnD1("d1.xboxlive.cn"),
        XboxCnD2("d2.xboxlive.cn"),
        XboxComD1("d1.xboxlive.com"),
        XboxComD2("d2.xboxlive.com"),
    }

    private val XBOX_CDN_HOSTS = listOf(
        "assets1.xboxlive.cn",
        "assets2.xboxlive.cn",
        "assets1.xboxlive.com",
        "assets2.xboxlive.com",
        "xvcf1.xboxlive.com",
        "xvcf2.xboxlive.com",
        "d1.xboxlive.cn",
        "d2.xboxlive.cn",
        "d1.xboxlive.com",
        "d2.xboxlive.com",
    )

    data class WuDownloadTask(
        val version: WUDownloadClient.WUVersion,
        val source: WUDownloadSource = WUDownloadSource.Auto,
        val installVersionName: String = version.name,
    )

    fun availableSources(@Suppress("UNUSED_PARAMETER") ver: WUDownloadClient.WUVersion): List<WUDownloadSource> {
        return listOf(
            WUDownloadSource.Auto,
            WUDownloadSource.XboxCnAssets1,
            WUDownloadSource.XboxCnAssets2,
            WUDownloadSource.XboxComAssets1,
            WUDownloadSource.XboxComAssets2,
            WUDownloadSource.XboxComXvcf1,
            WUDownloadSource.XboxComXvcf2,
            WUDownloadSource.XboxCnD1,
            WUDownloadSource.XboxCnD2,
            WUDownloadSource.XboxComD1,
            WUDownloadSource.XboxComD2,
        )
    }

    fun getSourceHost(source: WUDownloadSource): String? = when (source) {
        WUDownloadSource.XboxCnAssets1 -> "assets1.xboxlive.cn"
        WUDownloadSource.XboxCnAssets2 -> "assets2.xboxlive.cn"
        WUDownloadSource.XboxComAssets1 -> "assets1.xboxlive.com"
        WUDownloadSource.XboxComAssets2 -> "assets2.xboxlive.com"
        WUDownloadSource.XboxComXvcf1 -> "xvcf1.xboxlive.com"
        WUDownloadSource.XboxComXvcf2 -> "xvcf2.xboxlive.com"
        WUDownloadSource.XboxCnD1 -> "d1.xboxlive.cn"
        WUDownloadSource.XboxCnD2 -> "d2.xboxlive.cn"
        WUDownloadSource.XboxComD1 -> "d1.xboxlive.com"
        WUDownloadSource.XboxComD2 -> "d2.xboxlive.com"
        WUDownloadSource.Auto -> null
    }

    suspend fun pingSourceLatency(source: WUDownloadSource): Long? = withContext(Dispatchers.IO) {
        val host = getSourceHost(source) ?: return@withContext null
        try {
            val start = System.currentTimeMillis()
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress(host, 80), 3000)
            }
            System.currentTimeMillis() - start
        } catch (_: Exception) {
            try {
                val start = System.currentTimeMillis()
                java.net.Socket().use { socket ->
                    socket.connect(java.net.InetSocketAddress(host, 443), 3000)
                }
                System.currentTimeMillis() - start
            } catch (_: Exception) {
                null
            }
        }
    }

    data class InstallProgress(
        val phase: String = "",          // "downloading" | "installing" | "done" | "error"
        val message: String = "",        // 人类可读状态
        val fraction: Float = 0f,        // 0..1
        val versionKey: String = "",     // "${version}_WU"
    )

    private val _installProgress = MutableStateFlow(InstallProgress())
    val installProgress: StateFlow<InstallProgress> = _installProgress.asStateFlow()

    // 全局下载状态
    private val _downloadingVersions = MutableStateFlow<Set<String>>(emptySet())
    val downloadingVersions: StateFlow<Set<String>> = _downloadingVersions.asStateFlow()

    private val _pausedVersionKeys = MutableStateFlow<Set<String>>(emptySet())
    val pausedVersionKeys: StateFlow<Set<String>> = _pausedVersionKeys.asStateFlow()

    private val _downloadResults = MutableStateFlow<Map<String, String>>(emptyMap())
    val downloadResults: StateFlow<Map<String, String>> = _downloadResults.asStateFlow()

    // 全局协程作用域
    private val globalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // 保存 Job 引用用于取消
    private val activeJobs = ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    private val pausedVersions = ConcurrentHashMap.newKeySet<String>()
    private val closedVersions = ConcurrentHashMap.newKeySet<String>()
    private val resumableEntries = ConcurrentHashMap<String, BedrockVersionCatalog.BedrockVersionEntry>()
    private val resumableWuEntries = ConcurrentHashMap<String, WuDownloadTask>()
    private val lastEmitTimeMs = ConcurrentHashMap<String, Long>()
    private val lastEmitProgress = ConcurrentHashMap<String, InstallProgress>()

    fun markDownloading(key: String) {
        closedVersions.remove(key)
        pausedVersions.remove(key)
        _pausedVersionKeys.value = _pausedVersionKeys.value - key
        _downloadingVersions.value = _downloadingVersions.value + key
        _downloadResults.value = _downloadResults.value - key
    }

    fun markDone(key: String, result: String) {
        if (key in closedVersions || key in pausedVersions) {
            activeJobs.remove(key)
            return
        }
        _downloadingVersions.value = _downloadingVersions.value - key
        _pausedVersionKeys.value = _pausedVersionKeys.value - key
        _downloadResults.value = _downloadResults.value + (key to result)
        activeJobs.remove(key)
        lastEmitTimeMs.remove(key)
        lastEmitProgress.remove(key)
        VersionRepository.notifyChanged()
    }

    /**
     * 取消下载任务。
     */
    fun cancelDownload(versionKey: String) {
        closedVersions.add(versionKey)
        pausedVersions.remove(versionKey)
        _pausedVersionKeys.value = _pausedVersionKeys.value - versionKey
        resumableEntries.remove(versionKey)
        resumableWuEntries.remove(versionKey)
        activeJobs[versionKey]?.cancel()
        activeJobs.remove(versionKey)
        deletePartialDownload(versionKey)
        _downloadingVersions.value = _downloadingVersions.value - versionKey
        _downloadResults.value = _downloadResults.value - versionKey
        lastEmitProgress.remove(versionKey)
        DownloadHub.close("bedrock_$versionKey")
        println("[BDM] 取消下载: $versionKey")
    }

    fun pauseDownload(versionKey: String) {
        val lastFrac = lastEmitProgress[versionKey]?.fraction ?: _installProgress.value.fraction
        pausedVersions.add(versionKey)
        _pausedVersionKeys.value = _pausedVersionKeys.value + versionKey
        activeJobs[versionKey]?.cancel(CancellationException("基岩版下载已暂停"))
        activeJobs.remove(versionKey)
        _downloadingVersions.value = _downloadingVersions.value - versionKey
        DownloadHub.upsert(DownloadHub.HubTask(
            id = "bedrock_$versionKey",
            name = "基岩版 $versionKey",
            type = DownloadHub.TaskType.BedrockVersion,
            status = DownloadHub.TaskStatus.Paused,
            step = "已暂停 (${(lastFrac * 100).toInt().coerceIn(0, 99)}%) · 点击继续恢复下载",
            fraction = lastFrac,
        ))
    }

    fun resumeDownload(versionKey: String) {
        if (versionKey in closedVersions || _downloadingVersions.value.contains(versionKey)) return
        DownloadHub.prepareTask("bedrock_$versionKey")
        resumableEntries[versionKey]?.let {
            launchDownload(it)
            return
        }
        resumableWuEntries[versionKey]?.let {
            launchDownloadWU(it.version, it.source, it.installVersionName)
        }
    }

    private fun deletePartialDownload(versionKey: String) {
        runCatching {
            val version = versionKey.substringBefore("_")
            val settings = runBlocking { AppSettings.load() }
            val cacheDir = File(settings.minecraftDir, "bedrock_versions/cache")
            cacheDir.listFiles()?.forEach { file ->
                if (file.name.contains(version) && (file.name.endsWith(".part") || file.name.endsWith(".filepart") || file.name.endsWith(".filepart.parts") || file.name.endsWith(".chunk"))) {
                    file.delete()
                }
            }
        }
    }

    /**
     * 在全局作用域中启动下载+安装，切换页面也不会中断。
     */
    fun launchDownload(entry: BedrockVersionCatalog.BedrockVersionEntry) {
        val versionKey = "${entry.version}_${entry.arch}"
        if (_downloadingVersions.value.contains(versionKey)) return // 防重复
        if (_downloadingVersions.value.isNotEmpty()) {
            _downloadResults.value = _downloadResults.value + (versionKey to "已有基岩下载任务进行中，请先完成或取消")
            return
        }
        closedVersions.remove(versionKey)
        pausedVersions.remove(versionKey)
        _pausedVersionKeys.value = _pausedVersionKeys.value - versionKey
        DownloadHub.prepareTask("bedrock_$versionKey")
        resumableEntries[versionKey] = entry
        markDownloading(versionKey)
        DownloadHub.registerControls(
            id = "bedrock_$versionKey",
            onPause = { pauseDownload(versionKey) },
            onResume = { resumeDownload(versionKey) },
            onClose = { cancelDownload(versionKey) },
        )
        val job = globalScope.launch {
            try {
                val msg = download(entry)
                markDone(versionKey, msg)
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (!pausedVersions.contains(versionKey)) {
                    markDone(versionKey, "已取消")
                }
            } catch (e: Exception) {
                markDone(versionKey, "失败: ${e.message}")
            }
        }
        activeJobs[versionKey] = job
    }

    fun launchDownloadWU(
        ver: WUDownloadClient.WUVersion,
        source: WUDownloadSource = WUDownloadSource.Auto,
        installVersionName: String = ver.name,
    ) {
        val effectiveInstallName = installVersionName.trim().ifBlank { ver.name }
        val versionKey = "${effectiveInstallName}_${ver.packageType}"
        if (_downloadingVersions.value.contains(versionKey)) return
        if (_downloadingVersions.value.isNotEmpty()) {
            _downloadResults.value = _downloadResults.value + (versionKey to "已有基岩下载任务进行中，请先完成或取消")
            return
        }
        closedVersions.remove(versionKey)
        pausedVersions.remove(versionKey)
        _pausedVersionKeys.value = _pausedVersionKeys.value - versionKey
        DownloadHub.prepareTask("bedrock_$versionKey")
        resumableWuEntries[versionKey] = WuDownloadTask(ver, source, effectiveInstallName)
        markDownloading(versionKey)
        DownloadHub.registerControls(
            id = "bedrock_$versionKey",
            onPause = { pauseDownload(versionKey) },
            onResume = { resumeDownload(versionKey) },
            onClose = { cancelDownload(versionKey) },
        )
        val job = globalScope.launch {
            try {
                val msg = downloadWU(ver, source, effectiveInstallName)
                markDone(versionKey, msg)
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (!pausedVersions.contains(versionKey)) {
                    markDone(versionKey, "已取消")
                }
            } catch (e: Exception) {
                markDone(versionKey, "失败: ${e.message}")
            }
        }
        activeJobs[versionKey] = job
    }

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/125.0.0.0"

    private fun bedrockVersionKey(ver: WUDownloadClient.WUVersion): String = "${ver.name}_${ver.packageType}"

    suspend fun downloadWU(
        ver: WUDownloadClient.WUVersion,
        source: WUDownloadSource = WUDownloadSource.Auto,
        installVersionName: String = ver.name,
    ): String = withContext(Dispatchers.IO) {
        val effectiveInstallName = installVersionName.trim().ifBlank { ver.name }
        val versionKey = "${effectiveInstallName}_${ver.packageType}"
        try {
            val settings = AppSettings.load()
            val cacheDir = File(settings.minecraftDir, "bedrock_versions/cache")
            cacheDir.mkdirs()

            if (!ver.isGdk) {
                emit(versionKey, "error", "已停止支持 UWP 版本下载，请选择 GDK / MSIXVC 版本", 0f)
                return@withContext "下载失败: 已停止支持 UWP 版本下载"
            }

            val resolvedFileName = "Minecraft-${ver.name}-GDK.msixvc"
            val fileSize = -1L

            emit(versionKey, "downloading", "正在选择最快 GDK 下载源...", 0.02f)
            val resolvedUrl = chooseGdkDownloadUrl(ver.downloadUrls, source)
                ?: run {
                    emit(versionKey, "downloading", "正在查询 Xbox Catalog 获取 GDK 链接...", 0.03f)
                    resolveGdkUrlFromXboxCatalog(ver.name, ver.isPreview)
                }
                ?: return@withContext "下载失败: 未找到 ${ver.name} 的 GDK / MSIXVC 下载链接"

            val targetFile = File(cacheDir, resolvedFileName)
            val cachedPkg = findValidPackageCache(ver.name, ver.packageType, targetFile, ver.md5)

            if (cachedPkg != null) {
                emit(versionKey, "downloading", "命中 MD3L 全局包缓存", 0.95f)
            } else {
                emit(versionKey, "downloading", "正在自适应多线程下载 ${ver.name}...", 0.05f)
                val candidateUrls = buildOrderedGdkUrls(
                    seedUrls = (listOf(resolvedUrl) + ver.downloadUrls).distinct(),
                    source = source,
                )
                val ok = WUDownloadClient.downloadCandidates(
                    urls = candidateUrls,
                    dest = targetFile,
                    expectedSize = fileSize,
                    expectedMd5 = ver.md5.takeIf { it.isNotBlank() },
                    preservePartOnCancel = true,
                    isExternalCancelled = { versionKey in pausedVersions || versionKey in closedVersions },
                ) { downloaded, total, speedBps ->
                    val frac = if (total > 0) (downloaded.toFloat() / total).coerceIn(0f, 1f) * 0.65f else 0.05f
                    val mb = downloaded / (1024.0 * 1024.0)
                    val totalMb = if (total > 0) " / ${"%.0f".format(total / (1024.0 * 1024.0))} MB" else ""
                    val speed = "${"%.1f".format(speedBps / (1024.0 * 1024.0))} MB/s"
                    emit(versionKey, "downloading", "下载中 ${"%.1f".format(mb)} MB$totalMb · $speed", frac)
                }
                if (!isActive) throw CancellationException("基岩版下载已暂停")
                if (!ok) {
                    emit(versionKey, "error", "下载失败", 0f)
                    return@withContext "下载失败"
                }
                recordPackageCache(ver.name, ver.packageType, targetFile, ver.md5)
            }

            return@withContext installGdk(targetFile, effectiveInstallName, versionKey, settings)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            emit(versionKey, "error", "失败: ${e.message}", 0f)
            "失败: ${e.message}"
        }
    }

    private fun buildOrderedGdkUrls(seedUrls: List<String>, source: WUDownloadSource): List<String> {
        val preferredHost = getSourceHost(source)
        val expanded = LinkedHashSet<String>()
        if (preferredHost != null) {
            chooseGdkDownloadUrl(seedUrls, source)?.let { expanded.add(it) }
        }
        val pathSeeds = seedUrls.mapNotNull { u ->
            runCatching {
                val uri = URI(u)
                if ("xboxlive." in (uri.host ?: "")) uri else null
            }.getOrNull()
        }
        for (uri in pathSeeds) {
            for (host in XBOX_CDN_HOSTS) {
                runCatching {
                    URI(uri.scheme ?: "http", uri.userInfo, host, uri.port, uri.path, uri.query, uri.fragment).toString()
                }.getOrNull()?.let { expanded.add(it) }
            }
        }
        expanded.addAll(seedUrls)
        return expanded.toList()
    }

    private fun packageCacheIndexFile(): File {
        val dir = File(LauncherDirs.dataDir, "cache")
        dir.mkdirs()
        return File(dir, "bedrock_package_cache.json")
    }

    private fun findValidPackageCache(version: String, packageType: String, targetFile: File, expectedMd5: String): File? {
        if (targetFile.exists() && targetFile.length() > 10_000_000L) {
            if (expectedMd5.isBlank() || BedrockAdaptiveDownloader.verifyMd5(targetFile, expectedMd5)) {
                return targetFile
            }
            targetFile.delete()
        }
        val idxFile = packageCacheIndexFile()
        if (!idxFile.exists()) return null
        val key = "${version}_$packageType"
        val line = runCatching {
            idxFile.readLines(Charsets.UTF_8).firstOrNull { it.startsWith("$key|") }
        }.getOrNull() ?: return null
        val parts = line.split("|")
        val path = parts.getOrNull(1) ?: return null
        val file = File(path)
        if (!file.exists() || file.length() <= 10_000_000L) return null
        val md5ToCheck = expectedMd5.ifBlank { parts.getOrNull(2).orEmpty() }
        if (md5ToCheck.isNotBlank() && !BedrockAdaptiveDownloader.verifyMd5(file, md5ToCheck)) return null
        if (file.absolutePath != targetFile.absolutePath) {
            runCatching { file.copyTo(targetFile, overwrite = true) }
        }
        return targetFile
    }

    private fun recordPackageCache(version: String, packageType: String, file: File, md5: String) {
        if (!file.exists() || file.length() <= 0L) return
        runCatching {
            val idxFile = packageCacheIndexFile()
            val key = "${version}_$packageType"
            val existing = if (idxFile.exists()) idxFile.readLines(Charsets.UTF_8).filterNot { it.startsWith("$key|") } else emptyList()
            val updated = existing + "$key|${file.absolutePath}|$md5|${file.length()}"
            idxFile.writeText(updated.joinToString("\n"), Charsets.UTF_8)
        }
    }

    private fun chooseGdkDownloadUrl(urls: List<String>, source: WUDownloadSource): String? {
        fun pickByHost(host: String): String? {
            val exact = urls.firstOrNull { host in it }
            if (exact != null) return exact
            val seed = urls.firstOrNull { "xboxlive." in it } ?: return null
            return runCatching {
                val uri = URI(seed)
                URI(uri.scheme, uri.userInfo, host, uri.port, uri.path, uri.query, uri.fragment).toString()
            }.getOrNull() ?: urls.firstOrNull()
        }

        val host = getSourceHost(source)
        return if (host != null) {
            pickByHost(host)
        } else {
            pickFastestGdkUrl(urls)
        }
    }

    private fun pickFastestGdkUrl(urls: List<String>): String? {
        if (urls.isEmpty()) return null
        val allExpanded = linkedSetOf<String>()
        allExpanded.addAll(urls)
        urls.firstOrNull { "xboxlive." in it }?.let { seed ->
            runCatching {
                val uri = URI(seed)
                XBOX_CDN_HOSTS.forEach { host ->
                    allExpanded.add(URI(uri.scheme ?: "http", uri.userInfo, host, uri.port, uri.path, uri.query, uri.fragment).toString())
                }
            }
        }
        val candidates = allExpanded.take(10)
        if (candidates.size == 1) return candidates.first()

        data class Probe(val url: String, val ms: Long)
        val results = java.util.concurrent.CopyOnWriteArrayList<Probe>()
        val threads = candidates.map { url ->
            Thread {
                val ms = BedrockAdaptiveDownloader.measureLatencyMs(url, timeoutSec = 4)
                if (ms < Long.MAX_VALUE) {
                    results.add(Probe(url, ms))
                }
            }.also { it.isDaemon = true; it.start() }
        }
        threads.forEach { it.join(4_500) }

        return results.minByOrNull { it.ms }?.url
            ?: candidates.firstOrNull { "xboxlive.cn" in it }
            ?: candidates.firstOrNull()
    }

    private suspend fun resolveGdkUrlFromXboxCatalog(versionName: String, isPreview: Boolean): String? = withContext(Dispatchers.IO) {
        val productId = if (isPreview) "9p5x4qvlc2xr" else "9nblggh2jhxj"
        val candidates = listOf(
            "https://displaycatalog.mp.microsoft.com/v7.0/products/$productId?ms-cv=0&fieldsTemplate=Details&market=US&languages=en-US",
            "https://displaycatalog.mp.microsoft.com/v7.0/products/$productId?ms-cv=0&fieldsTemplate=Details&market=CN&languages=zh-CN",
        )
        for (apiUrl in candidates) {
            runCatching {
                val json = BedrockAdaptiveDownloader.fetchText(apiUrl, timeoutSec = 15)
                if (json.length < 100) return@runCatching null

                val urlRegex = Regex(""""Uri"\s*:\s*"(https?://[^"]+\.msixvc[^"]*)"""", RegexOption.IGNORE_CASE)
                val allUrls = urlRegex.findAll(json).map { it.groupValues[1] }.toList()
                val versionMatch = allUrls.firstOrNull { versionName in it }
                if (versionMatch != null) return@withContext versionMatch
                allUrls.firstOrNull { "xboxlive.cn" in it }
                    ?: allUrls.firstOrNull { "xboxlive.com" in it }
                    ?: allUrls.firstOrNull()
            }.getOrNull()?.let { return@withContext it }
        }
        null
    }

    suspend fun download(entry: BedrockVersionCatalog.BedrockVersionEntry): String = withContext(Dispatchers.IO) {
        val versionKey = "${entry.version}_${entry.arch}"
        try {
            val settings = AppSettings.load()
            val cacheDir = File(settings.minecraftDir, "bedrock_versions/cache")
            cacheDir.mkdirs()
            val targetFile = File(cacheDir, entry.fileName)

            // Phase 1: 尝试直接 HTTP 下载
            if (targetFile.exists() && targetFile.length() > 0 &&
                (entry.fileSize <= 0 || targetFile.length() >= entry.fileSize * 0.95)) {
                println("[BDM] 缓存命中: ${entry.fileName} (${targetFile.length()} bytes)")
            } else {
                val downloadUrl = entry.downloadUrl
                if (downloadUrl.isBlank()) {
                    emit(versionKey, "error", "URL 为空", 0f)
                    return@withContext "安装失败: URL 为空"
                }

                emit(versionKey, "downloading", "正在下载 ${entry.version}...", 0f)
                println("[BDM] 开始下载: $downloadUrl")

                val result = directDownload(downloadUrl, targetFile, entry.fileSize, isCancelled = { !isActive }) { downloaded, total ->
                    val frac = if (total > 0) (downloaded.toFloat() / total).coerceIn(0f, 1f) else 0f
                    val mb = downloaded / (1024.0 * 1024.0)
                    emit(versionKey, "downloading", "下载中 ${"%.1f".format(mb)} MB...", frac)
                }
                if (!isActive) throw CancellationException("基岩版下载已暂停")

                when (result) {
                    DownloadResult.CLOUDFLARE_BLOCKED, DownloadResult.FAILED -> {
                        println("[BDM] 直接下载失败，启用后台 Edge 下载")
                        emit(versionKey, "downloading", "正在启动后台下载引擎...", 0.05f)

                        val downloaded = SilentEdgeDownloader.download(
                            url = downloadUrl,
                            downloadDir = cacheDir,
                            timeoutMs = 10 * 60 * 1000L,
                            isCancelled = { !isActive },
                        ) { status ->
                            emit(versionKey, "downloading", status, 0.3f)
                        }
                        if (!isActive) throw CancellationException("基岩版下载已暂停")

                        if (downloaded == null) {
                            emit(versionKey, "error", "下载失败: 后台下载超时", 0f)
                            return@withContext "安装失败: 下载超时"
                        }

                        if (downloaded.name != targetFile.name) {
                            downloaded.copyTo(targetFile, overwrite = true)
                            downloaded.delete()
                        }
                        println("[BDM] Edge 下载完成: ${targetFile.length()} bytes")
                    }
                    DownloadResult.SUCCESS -> {
                        println("[BDM] 直接下载完成: ${targetFile.length()} bytes")
                    }
                }
            }

            installLocalFile(targetFile, entry.version, versionKey, settings)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            println("[BDM] 安装异常: ${e.message}")
            emit(versionKey, "error", "安装失败: ${e.message}", 0f)
            "安装失败: ${e.message}"
        }
    }

    private fun installGdk(
        file: File, version: String, versionKey: String, settings: AppSettings,
    ): String {
        val versionDir = File(settings.minecraftDir, "bedrock_versions/$version")
        if (versionDir.exists()) versionDir.deleteRecursively()
        versionDir.mkdirs()

        // 纯 Kotlin XVD 解码器（针对 .msixvc GDK 格式）
        if (file.extension.lowercase() == "msixvc") {
            println("[BDM-GDK] 使用纯 Kotlin XVD 解码器...")
            emit(versionKey, "installing", "正在 XVD 解码解压...", 0.66f)
            val xvdProgress = GdkXvdExtractor.ExtractProgress { cur, total, name ->
                val fraction = 0.66f + (cur.toFloat() / total.coerceAtLeast(1)) * 0.29f
                emit(versionKey, "installing",
                    "正在解压 ($cur/$total) $name", fraction)
            }
            val xvdOk = GdkXvdExtractor.extract(file, versionDir, GDK_CIK_GUID, GDK_CIK_KEY, xvdProgress)
            if (!xvdOk) {
                val msg = "XVD 解码器解压失败"
                runCatching { versionDir.deleteRecursively() }
                emit(versionKey, "error", msg, 0f)
                return "安装失败: $msg"
            }
            println("[BDM-GDK] XVD 解码器解压成功")
        } else {
            // 非 msixvc 走标准 Bundle 解压
            emit(versionKey, "installing", "正在解压...", 0.66f)
            try {
                BedrockLaunchEngine().extractAppxBundle(file.absolutePath, versionDir, "x64") { cur, total, name ->
                    val fraction = 0.66f + (cur.toFloat() / total.coerceAtLeast(1)) * 0.29f
                    emit(versionKey, "installing",
                        "正在解压 ($cur/$total) $name", fraction)
                }
                println("[BDM-GDK] extractAppxBundle 解压成功")
            } catch (e2: Exception) {
                println("[BDM-GDK] extractAppxBundle 解压失败: ${e2.message}, 尝试通用解压")
                safeExtract(file, versionDir, versionKey)
            }
        }

        val manifest = File(versionDir, "AppxManifest.xml")
        val exe = File(versionDir, "Minecraft.Windows.exe")
        if (manifest.exists() && exe.exists()) {
            emit(versionKey, "installing", "正在安装基岩运行依赖...", 0.95f)
            ensureFrameworkDeps(versionKey)
            markInstalledVersion(settings, version, file)
            emit(versionKey, "done", "GDK 安装完成: $version", 1f)
            return "安装完成: $version"
        }

        val msg = "GDK 解压完成但目录不完整，缺少 Minecraft.Windows.exe 或 AppxManifest.xml\n\n" +
            "可能的原因：\n" +
            "• XVD 解码失败，MSIXVC 包体可能使用了不同的 CIK 密钥，或包体已损坏。\n" +
            "• 也可尝试通过「设置 → 基岩版设置」切换下载源后重新下载。\n" +
            "• 若持续失败，可暂时使用旧版 UWP 版本（1.20.x 及以下）。"
        runCatching { versionDir.deleteRecursively() }
        emit(versionKey, "error", msg, 0f)
        return "安装失败: $msg"
    }


    private fun installAppx(
        file: File, version: String, versionKey: String, settings: AppSettings,
    ): String {
        emit(versionKey, "installing", "正在解压到版本目录 $version...", 0.5f)
        val extractDir = File(settings.minecraftDir, "bedrock_versions/$version")
        if (extractDir.exists()) extractDir.deleteRecursively()
        extractDir.mkdirs()

        // msixvc → 优先使用纯 Kotlin XVD 解码器
        val extracted = if (file.extension.lowercase() == "msixvc") {
            println("[BDM] MSIXVC 使用纯 Kotlin XVD 解码器...")
            val xvdProgress = GdkXvdExtractor.ExtractProgress { cur, total, name ->
                val fraction = 0.30f + (cur.toFloat() / total.coerceAtLeast(1)) * 0.30f
                emit(versionKey, "installing",
                    "正在解压 ($cur/$total) $name", fraction)
            }
            GdkXvdExtractor.extract(file, extractDir, GDK_CIK_GUID, GDK_CIK_KEY, xvdProgress)
        } else {
            try {
                BedrockLaunchEngine().extractAppxBundle(file.absolutePath, extractDir, "x64") { cur, total, name ->
                    val fraction = 0.30f + (cur.toFloat() / total.coerceAtLeast(1)) * 0.30f
                    emit(versionKey, "installing",
                        "正在解压 ($cur/$total) $name", fraction)
                }
                true
            } catch (e: Exception) {
                if (file.extension.lowercase() == "appxbundle" || file.extension.lowercase() == "msixbundle") {
                    println("[BDM] Bundle 严格 x64 解包失败: ${e.message}")
                    false
                } else {
                    println("[BDM] 标准 Appx 解包失败: ${e.message}, 尝试通用解压")
                    safeExtract(file, extractDir, versionKey)
                }
            }
        }
        if (!extracted) {
            emit(versionKey, "error", "解压失败: $version", 0f)
            return "安装失败: 解压失败"
        }

        val manifest = File(extractDir, "AppxManifest.xml")
        val blockMap = File(extractDir, "AppxBlockMap.xml")
        val contentTypes = File(extractDir, "[Content_Types].xml")
        val exe = File(extractDir, "Minecraft.Windows.exe")
        val missing = listOf(
            "AppxManifest.xml" to manifest,
            "AppxBlockMap.xml" to blockMap,
            "[Content_Types].xml" to contentTypes,
            "Minecraft.Windows.exe" to exe,
        ).firstOrNull { !it.second.exists() }?.first
        if (missing != null) {
            emit(versionKey, "error", "安装包不是完整基岩版 Appx，缺少 $missing。可能是下载不完整或包体已损坏。", 0f)
            return "安装失败: 安装包不完整（缺少 $missing）\n\n" +
                "可能的原因与解决方案：\n" +
                "• GDK 版本的 MSIXVC 包体已通过 XVD 解码器解压但仍缺失文件，可能使用了不同的 CIK 密钥。\n" +
                "• 下载的安装包可能不完整，请删除版本后重新下载。\n" +
                "• 或通过「设置 → 基岩版设置」切换下载源后重试。\n" +
                "• 也可尝试下载旧版 UWP（1.20.x 及以下）作为临时替代。"
        }

        emit(versionKey, "installing", "正在安装基岩运行依赖...", 0.9f)
        ensureFrameworkDeps(versionKey)

        markInstalledVersion(settings, version, file)
        emit(versionKey, "done", "安装完成，启动时将注册隔离版本: $version", 1f)
        return "安装完成: $version"
    }

    private fun markInstalledVersion(settings: AppSettings, version: String, file: File) {
        val versionDir = File(settings.minecraftDir, "bedrock_versions/$version")
        versionDir.mkdirs()
        File(versionDir, ".installed").writeText(
            "version=$version\nsource=${file.absolutePath}\ninstalledAt=${System.currentTimeMillis()}\n",
            Charsets.UTF_8,
        )
        val cfgDir = File(versionDir, "config/md3l")
        cfgDir.mkdirs()
        val cfgFile = File(cfgDir, "config.json")
        if (!cfgFile.exists()) {
            val isGdk = file.extension.equals("msixvc", ignoreCase = true) ||
                version.split(".").let { parts ->
                    val p0 = parts.getOrNull(0)?.toIntOrNull() ?: 0
                    val p1 = parts.getOrNull(1)?.toIntOrNull() ?: 0
                    val p2 = parts.getOrNull(2)?.toIntOrNull() ?: 0
                    p0 > 1 || (p0 == 1 && (p1 > 21 || (p1 == 21 && p2 >= 120)))
                }
            val cfgJson = """
{
  "Version": "$version",
  "VersionName": "$version",
  "BuildType": "${if (isGdk) "GDK" else "UWP"}",
  "VersionType": "Release",
  "BodyFile": "Minecraft.Windows.exe",
  "IsVersionIsolated": false,
  "IsEditModel": false,
  "IsModes": false,
  "OtherCommand": ""
}
            """.trimIndent()
            cfgFile.writeText(cfgJson, Charsets.UTF_8)
        }
    }

    private fun ensureFrameworkDeps(versionKey: String) {
        data class Dep(val name: String, val pkgPrefix: String, val url: String)
        val deps = listOf(
            Dep("VCLibs 14.00 UWPDesktop",
                "Microsoft.VCLibs.140.00.UWPDesktop",
                "https://aka.ms/Microsoft.VCLibs.x64.14.00.Desktop.appx"),
            Dep("VCLibs 14.00",
                "Microsoft.VCLibs.140.00",
                "https://aka.ms/Microsoft.VCLibs.x64.14.00.Desktop.appx"),
        )

        val installed: Set<String> = try {
            val proc = ProcessBuilder("powershell", "-NoProfile", "-Command",
                "Get-AppxPackage | ForEach-Object { Write-Output \$_.Name }")
                .redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            proc.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)
            out.lines().map { it.trim() }.filter { it.isNotBlank() }.toSet()
        } catch (_: Exception) { emptySet() }

        for (dep in deps) {
            val found = installed.any { it.startsWith(dep.pkgPrefix, ignoreCase = true) }
            if (found) {
                println("[BDM] ✓ ${dep.name} 已安装")
                continue
            }
            println("[BDM] ✗ ${dep.name} 缺失，正在自动安装...")
            emit(versionKey, "installing", "正在安装依赖: ${dep.name}...", 0.92f)
            try {
                val script = """
                    ${'$'}ProgressPreference = 'SilentlyContinue'
                    ${'$'}tmp = Join-Path ${'$'}env:TEMP '${dep.pkgPrefix}.appx'
                    try {
                        Invoke-WebRequest -Uri '${dep.url}' -OutFile ${'$'}tmp -UseBasicParsing
                        Add-AppxPackage -Path ${'$'}tmp -ErrorAction Stop
                        Remove-Item ${'$'}tmp -Force -ErrorAction SilentlyContinue
                        Write-Output 'DEP_OK'
                    } catch {
                        Write-Output "DEP_FAIL: ${'$'}(${'$'}_.Exception.Message)"
                    }
                """.trimIndent()
                val proc = ProcessBuilder("powershell", "-NoProfile", "-Command", script)
                    .redirectErrorStream(true).start()
                val out = proc.inputStream.bufferedReader().readText()
                proc.waitFor()
                println("[BDM] 依赖安装 ${dep.name}: $out")
            } catch (e: Exception) {
                println("[BDM] 依赖安装异常 ${dep.name}: ${e.message}")
            }
        }
    }

    private fun safeExtract(zipFile: File, targetDir: File, versionKey: String): Boolean {
        try {
            emit(versionKey, "installing", "正在高速解压...", 0.6f)
            val proc = ProcessBuilder(
                "tar", "-xf", zipFile.absolutePath, "-C", targetDir.absolutePath
            ).redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText()
            val ok = proc.waitFor() == 0
            println("[BDM] tar> exit=${proc.exitValue()}, output=$output")
            if (ok) return true
        } catch (e: Exception) {
            println("[BDM] tar 解压失败: ${e.message}, 尝试 Java ZIP")
        }

        try {
            extractZipWithProgress(zipFile, targetDir, versionKey)
            return true
        } catch (e: Exception) {
            println("[BDM] Java ZIP 解压失败: ${e.message}, 尝试 PowerShell 备选")
        }

        try {
            emit(versionKey, "installing", "使用 PowerShell 解压...", 0.6f)
            val src = zipFile.absolutePath.replace("'", "''")
            val dst = targetDir.absolutePath.replace("'", "''")
            val proc = ProcessBuilder(
                "powershell", "-NoProfile", "-Command",
                "Expand-Archive -Path '$src' -DestinationPath '$dst' -Force"
            ).redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText()
            val ok = proc.waitFor() == 0
            println("[BDM] Expand-Archive> exit=${proc.exitValue()}, output=$output")
            if (ok) return true
        } catch (e: Exception) {
            println("[BDM] PowerShell 解压也失败: ${e.message}")
        }

        return false
    }

    private fun installLocalFile(
        file: File, version: String, versionKey: String, settings: AppSettings,
    ): String {
        val ext = file.extension.lowercase()
        when (ext) {
            "msixvc" -> {
                // .msixvc 是 GDK/XVD 容器，必须走纯 Kotlin XVD 解码器，不能当普通 Appx 解压
                return installGdk(file, version, versionKey, settings)
            }
            "appx", "msixbundle", "appxbundle", "msix" -> {
                return installAppx(file, version, versionKey, settings)
            }
            "exe" -> {
                emit(versionKey, "installing", "正在从安装器中提取 .appx...", 0.3f)
                val extractDir = File(file.parentFile, "extract_${System.currentTimeMillis()}")
                extractDir.mkdirs()
                val appxFile = extractAppxFromExe(file, extractDir, versionKey)
                if (appxFile != null) {
                    println("[BDM] 提取到: ${appxFile.absolutePath} (${appxFile.length()} bytes)")
                    emit(versionKey, "installing", "正在安装 $version（Add-AppxPackage）...", 0.6f)
                    val proc = ProcessBuilder(
                        "powershell", "-NoProfile", "-Command",
                        "Add-AppxPackage -Path '${appxFile.absolutePath}' -ForceApplicationShutdown -ErrorAction Stop"
                    ).redirectErrorStream(true).start()
                    val output = proc.inputStream.bufferedReader().readText()
                    val exitCode = proc.waitFor()
                    try { extractDir.deleteRecursively() } catch (_: Exception) {}
                    if (exitCode != 0) {
                        println("[BDM] Add-AppxPackage 失败 (exit=$exitCode): $output")
                        emit(versionKey, "error", "安装失败: ${output.take(200)}", 0f)
                        return "安装失败: ${output.take(200)}"
                    }
                    println("[BDM] exe → appx → Add-AppxPackage 成功")
                } else {
                    println("[BDM] 无法提取 appx，尝试静默运行 exe")
                    try { extractDir.deleteRecursively() } catch (_: Exception) {}
                    emit(versionKey, "installing", "正在静默运行安装器...", 0.5f)
                    val proc = ProcessBuilder(file.absolutePath, "/S", "/VERYSILENT")
                        .directory(file.parentFile)
                        .redirectErrorStream(true)
                        .start()
                    proc.waitFor()
                }
            }
            else -> {
                emit(versionKey, "error", "不支持的格式: $ext", 0f)
                return "安装失败: 不支持的格式 $ext"
            }
        }
        emit(versionKey, "done", "安装完成: $version", 1f)
        println("[BDM] 安装完成: $version")
        return "安装完成: $version"
    }

    suspend fun downloadViaBrowser(
        detailPageUrl: String,
        version: String,
        versionKey: String,
    ): String = withContext(Dispatchers.IO) {
        try {
            val downloadsDir = File(System.getProperty("user.home"), "Downloads")
            val appxExts = setOf("appx", "msixbundle", "appxbundle")

            val existingFiles = downloadsDir.listFiles()
                ?.filter { it.extension.lowercase() in appxExts }
                ?.map { it.absolutePath }
                ?.toSet() ?: emptySet()

            emit(versionKey, "downloading", "正在打开浏览器下载页...", 0f)
            openInBrowser(detailPageUrl)

            emit(versionKey, "downloading", "等待浏览器下载中... 请在浏览器中点击下载", 0.05f)
            var newFile: File? = null
            val deadline = System.currentTimeMillis() + 10 * 60 * 1000L // 10 min

            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(2000)
                val currentFiles = downloadsDir.listFiles()
                    ?.filter { it.extension.lowercase() in appxExts && it.absolutePath !in existingFiles }
                    ?: emptyList()

                val downloading = downloadsDir.listFiles()
                    ?.any { it.name.contains("Minecraft", ignoreCase = true) &&
                            (it.extension == "crdownload" || it.extension == "partial" || it.extension == "tmp") }
                    ?: false

                if (downloading) {
                    emit(versionKey, "downloading", "浏览器正在下载中...", 0.2f)
                }

                val mcFile = currentFiles.find {
                    it.name.contains("Minecraft", ignoreCase = true) ||
                    it.name.contains("be-", ignoreCase = true)
                } ?: currentFiles.firstOrNull()

                if (mcFile != null && mcFile.length() > 1024 * 1024) {
                    val size1 = mcFile.length()
                    emit(versionKey, "downloading", "检测到文件: ${mcFile.name} (${"%.1f".format(size1 / 1048576.0)} MB)...", 0.5f)
                    Thread.sleep(3000)
                    val size2 = mcFile.length()
                    if (size1 == size2) {
                        newFile = mcFile
                        break
                    }
                    emit(versionKey, "downloading", "下载中 ${"%.1f".format(size2 / 1048576.0)} MB...", 0.6f)
                }
            }

            if (newFile == null) {
                emit(versionKey, "error", "未检测到下载文件（超时）", 0f)
                return@withContext "安装失败: 未检测到浏览器下载的文件"
            }

            println("[BDM] 检测到下载文件: ${newFile.absolutePath} (${newFile.length()} bytes)")

            val settings = AppSettings.load()
            val cacheDir = File(settings.minecraftDir, "bedrock_versions/cache")
            cacheDir.mkdirs()
            val cachedFile = File(cacheDir, newFile.name)
            emit(versionKey, "installing", "正在复制文件到缓存...", 0.7f)
            newFile.copyTo(cachedFile, overwrite = true)

            installLocalFile(cachedFile, version, versionKey, settings)
        } catch (e: Exception) {
            e.printStackTrace()
            emit(versionKey, "error", "安装失败: ${e.message}", 0f)
            "安装失败: ${e.message}"
        }
    }

    /**
     * 手动导入本地 .appx 文件并安装。
     */
    suspend fun installFromFile(file: File, version: String): String = withContext(Dispatchers.IO) {
        val versionKey = "${version}_import"
        try {
            val settings = AppSettings.load()
            val result = installLocalFile(file, version, versionKey, settings)
            VersionRepository.notifyChanged()
            result
        } catch (e: Exception) {
            emit(versionKey, "error", "安装失败: ${e.message}", 0f)
            "安装失败: ${e.message}"
        }
    }

    /**
     * 用系统浏览器打开 URL（绕过 Cloudflare）。
     */
    fun openInBrowser(url: String) {
        try {
            if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().browse(URI(url))
            } else {
                ProcessBuilder("cmd", "/c", "start", url).start()
            }
        } catch (e: Exception) {
            println("[BDM] 无法打开浏览器: ${e.message}")
            try { ProcessBuilder("cmd", "/c", "start", url).start() } catch (_: Exception) {}
        }
    }

    /**
     * 打开 Microsoft Store 中的 Minecraft 页面。
     */
    fun openMicrosoftStore() {
        try {
            ProcessBuilder("cmd", "/c", "start", "ms-windows-store://pdp/?ProductId=9NBLGGH2JHXJ").start()
        } catch (_: Exception) {}
    }

    enum class DownloadResult { SUCCESS, FAILED, CLOUDFLARE_BLOCKED }

    // ═══════════════════════════════════════════════════════════════════════
    //  直接 HTTP 下载 — 不经过 DownloadManager，带完整错误日志
    // ═══════════════════════════════════════════════════════════════════════

    private fun directDownload(
        url: String,
        dest: File,
        expectedSize: Long,
        isCancelled: () -> Boolean,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): DownloadResult {
        dest.parentFile?.mkdirs()
        var attempt = 0
        while (attempt < 3) {
            if (isCancelled()) throw CancellationException("基岩版下载已暂停")
            attempt++
            try {
                // 手动跟随重定向
                var currentUrl = url
                var conn: HttpURLConnection
                var redirects = 0
                while (true) {
                    if (isCancelled()) throw CancellationException("基岩版下载已暂停")
                    println("[BDM-DL] 请求 ($attempt/3): $currentUrl")
                    conn = URL(currentUrl).openConnection() as HttpURLConnection
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 120_000
                    conn.requestMethod = "GET"
                    conn.instanceFollowRedirects = false
                    conn.setRequestProperty("User-Agent", UA)
                    conn.setRequestProperty("Referer", "https://www.mcappx.com/")
                    conn.setRequestProperty("Accept", "*/*")

                    val code = conn.responseCode
                    println("[BDM-DL] 响应: HTTP $code")

                    if (code in 301..308) {
                        val loc = conn.getHeaderField("Location")
                        conn.disconnect()
                        if (loc.isNullOrBlank() || ++redirects > 10) {
                            println("[BDM-DL] 重定向失败: redirects=$redirects, location=$loc")
                            return DownloadResult.FAILED
                        }
                        currentUrl = if (loc.startsWith("http")) loc else URL(URL(currentUrl), loc).toString()
                        println("[BDM-DL] 重定向到: $currentUrl")
                        continue
                    }
                    break
                }

                if (conn.responseCode == 403) {
                    // 检测 Cloudflare JS 挑战
                    val errBody = try { conn.errorStream?.bufferedReader()?.readText()?.take(500) } catch (_: Exception) { null }
                    conn.disconnect()
                    if (errBody != null && (errBody.contains("Just a moment") || errBody.contains("cloudflare"))) {
                        println("[BDM-DL] 检测到 Cloudflare JS 挑战，无法直接下载")
                        return DownloadResult.CLOUDFLARE_BLOCKED
                    }
                    println("[BDM-DL] HTTP 403 (非 Cloudflare): $errBody")
                    return DownloadResult.CLOUDFLARE_BLOCKED // 403 都当作需要浏览器
                }

                if (conn.responseCode != 200) {
                    val errBody = try { conn.errorStream?.bufferedReader()?.readText()?.take(500) } catch (_: Exception) { null }
                    println("[BDM-DL] HTTP ${conn.responseCode}: $errBody")
                    conn.disconnect()
                    Thread.sleep(1000L * attempt)
                    continue
                }

                val contentLength = conn.contentLengthLong.let { if (it > 0) it else expectedSize }
                println("[BDM-DL] Content-Length: ${conn.contentLengthLong}, Content-Type: ${conn.contentType}")

                conn.inputStream.use { input ->
                    RandomAccessFile(dest, "rw").use { raf ->
                        val buffer = ByteArray(65536)
                        var totalRead = 0L
                        var read: Int
                        var lastReport = 0L
                        while (input.read(buffer).also { read = it } != -1) {
                            if (isCancelled()) throw CancellationException("基岩版下载已暂停")
                            raf.write(buffer, 0, read)
                            totalRead += read
                            if (totalRead - lastReport > 512 * 1024) {
                                onProgress(totalRead, contentLength)
                                lastReport = totalRead
                            }
                        }
                        onProgress(totalRead, contentLength)
                        println("[BDM-DL] 下载完成: $totalRead bytes")
                    }
                }
                conn.disconnect()
                return DownloadResult.SUCCESS
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("[BDM-DL] 下载异常 ($attempt/3): ${e.javaClass.simpleName}: ${e.message}")
                if (attempt < 3) Thread.sleep(2000L * attempt)
            }
        }
        return DownloadResult.FAILED
    }

    //  从 exe 安装器中提取 .appx

    private val APPX_EXTS = setOf("appx", "msixbundle", "appxbundle", "msix")

    private fun extractAppxFromExe(exeFile: File, extractDir: File, @Suppress("UNUSED_PARAMETER") versionKey: String): File? {

        try {
            ZipFile(exeFile).use { zip ->
                val appx = zip.entries().asSequence().firstOrNull { e ->
                    !e.isDirectory && e.name.substringAfterLast('.').lowercase() in APPX_EXTS
                }
                if (appx != null) {
                    val out = File(extractDir, File(appx.name).name)
                    zip.getInputStream(appx).use { i -> out.outputStream().use { o -> i.copyTo(o, 65536) } }
                    println("[BDM] ZIP提取成功: ${out.name}")
                    return out
                }
            }
        } catch (_: Exception) {}

  
        try {
            val proc = ProcessBuilder(
                "powershell", "-NoProfile", "-Command",
                "& 7z x '${exeFile.absolutePath}' -o'${extractDir.absolutePath}' -y 2>&1"
            ).redirectErrorStream(true).start()
            proc.inputStream.bufferedReader().readText()
            if (proc.waitFor() == 0) {
                val found = findAppxInDir(extractDir)
                if (found != null) { println("[BDM] 7z提取成功: ${found.name}"); return found }
            }
        } catch (_: Exception) {}


        try {
            val proc = ProcessBuilder(
                exeFile.absolutePath, "/VERYSILENT", "/SUPPRESSMSGBOXES",
                "/DIR=${extractDir.absolutePath}", "/SP-"
            ).redirectErrorStream(true).start()
            proc.waitFor()
            val found = findAppxInDir(extractDir)
            if (found != null) { println("[BDM] Inno提取成功: ${found.name}"); return found }
        } catch (_: Exception) {}

        return null
    }

    private fun findAppxInDir(dir: File): File? {
        return dir.walkTopDown().filter { f ->
            f.isFile && f.extension.lowercase() in APPX_EXTS && f.length() > 1_000_000
        }.maxByOrNull { it.length() }
    }


    //  ZIP 解压回退

    private fun extractZipWithProgress(zipFile: File, targetDir: File, versionKey: String) {
        ZipFile(zipFile).use { zip ->
            val entries = zip.entries().toList().filter { !it.isDirectory }
                .filter { e ->
                    !e.name.startsWith("AppxMetadata/") &&
                    !e.name.startsWith("[Content_Types]") &&
                    e.name != "AppxBlockMap.xml" &&
                    e.name != "AppxSignature.p7x"
                }
            val total = entries.size
            entries.forEachIndexed { idx, entry ->
                val outFile = File(targetDir, entry.name)
                if (!outFile.canonicalPath.startsWith(targetDir.canonicalPath)) return@forEachIndexed
                outFile.parentFile?.mkdirs()
                zip.getInputStream(entry).use { input: InputStream ->
                    outFile.outputStream().use { output -> input.copyTo(output, 65536) }
                }
                if (idx % 50 == 0 || idx == total - 1) {
                    val frac = (idx + 1).toFloat() / total
                    emit(versionKey, "extracting", "解压中 ${idx + 1}/$total ...", frac)
                }
            }
        }
    }

    private fun emit(versionKey: String, phase: String, message: String, fraction: Float) {
        if (versionKey in closedVersions || versionKey in pausedVersions) return
        val normalizedFraction = fraction.coerceIn(0f, 1f)
        val current = InstallProgress(phase, message, normalizedFraction, versionKey)
        val now = System.currentTimeMillis()
        val last = lastEmitProgress[versionKey]
        val lastTs = lastEmitTimeMs[versionKey] ?: 0L
        val force = phase == "done" || phase == "error" || phase == "installing" || phase == "extracting"
        val shouldEmit = force ||
            last == null ||
            phase != last.phase ||
            now - lastTs >= 110L ||
            kotlin.math.abs(normalizedFraction - last.fraction) >= 0.004f
        if (!shouldEmit) return

        lastEmitProgress[versionKey] = current
        lastEmitTimeMs[versionKey] = now
        _installProgress.value = current
        val status = when (phase) {
            "done" -> DownloadHub.TaskStatus.Done
            "error" -> DownloadHub.TaskStatus.Error
            else -> DownloadHub.TaskStatus.Running
        }
        DownloadHub.upsert(DownloadHub.HubTask(
            id = "bedrock_$versionKey", name = "基岩版 $versionKey",
            type = DownloadHub.TaskType.BedrockVersion,
            status = status, step = message, fraction = normalizedFraction,
            error = if (phase == "error") message else "",
        ))
    }
}
