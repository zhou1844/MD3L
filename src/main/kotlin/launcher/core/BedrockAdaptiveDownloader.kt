package launcher.core

import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/**
 * Adaptive multi-thread HTTP Range downloader & GitHub mirror selector built on JDK 17 HttpClient + FileChannel.
 * Automatically honors Windows system proxy settings / HTTP_PROXY env vars when present.
 */
object BedrockAdaptiveDownloader {

    private fun detectSystemProxySelector(): ProxySelector {
        val defaultSelector = ProxySelector.getDefault()
        return object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> {
                val explicit = resolveConfiguredProxy()
                if (explicit != null) return listOf(explicit)
                return runCatching { defaultSelector?.select(uri) }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?: listOf(Proxy.NO_PROXY)
            }

            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
                defaultSelector?.connectFailed(uri, sa, ioe)
            }
        }
    }

    @Volatile
    private var cachedProxyCheckedAt = 0L
    @Volatile
    private var cachedExplicitProxy: Proxy? = null

    private fun resolveConfiguredProxy(): Proxy? {
        val now = System.currentTimeMillis()
        if (now - cachedProxyCheckedAt < 10_000L) return cachedExplicitProxy

        val envProxy = System.getenv("HTTPS_PROXY")?.takeIf { it.isNotBlank() }
            ?: System.getenv("https_proxy")?.takeIf { it.isNotBlank() }
            ?: System.getenv("HTTP_PROXY")?.takeIf { it.isNotBlank() }
            ?: System.getenv("http_proxy")?.takeIf { it.isNotBlank() }

        var parsed = parseProxyEndpoint(envProxy)

        if (parsed == null && System.getProperty("os.name").orEmpty().lowercase().contains("win")) {
            parsed = readWindowsRegistryProxy()
        }

        cachedExplicitProxy = parsed
        cachedProxyCheckedAt = now
        return parsed
    }

    private fun parseProxyEndpoint(raw: String?): Proxy? {
        val s = raw?.trim().orEmpty()
        if (s.isBlank()) return null
        val cleaned = if ("://" in s) s.substringAfter("://") else s
        // Handle protocol-specific WinINET string like "http=127.0.0.1:7890;https=127.0.0.1:7890"
        val selected = if (";" in cleaned || "=" in cleaned) {
            cleaned.split(";").firstOrNull { it.contains("https=", true) }
                ?.substringAfter("=")
                ?: cleaned.split(";").firstOrNull()?.substringAfter("=")
                ?: return null
        } else cleaned
        val hostPort = selected.substringBefore('/').trim()
        val lastColon = hostPort.lastIndexOf(':')
        if (lastColon <= 0) return null
        val host = hostPort.substring(0, lastColon).trim()
        val port = hostPort.substring(lastColon + 1).toIntOrNull() ?: return null
        if (host.isBlank() || port !in 1..65535) return null
        return Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
    }

    private fun readWindowsRegistryProxy(): Proxy? {
        return runCatching {
            val proc = ProcessBuilder(
                "reg", "query",
                "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings",
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            proc.waitFor(2, TimeUnit.SECONDS)
            val enabled = Regex("""ProxyEnable\s+REG_DWORD\s+0x([0-9a-fA-F]+)""")
                .find(out)?.groupValues?.get(1)?.toIntOrNull(16) == 1
            if (!enabled) return null
            val server = Regex("""ProxyServer\s+REG_SZ\s+(.+)""")
                .find(out)?.groupValues?.get(1)?.trim() ?: return null
            parseProxyEndpoint(server)
        }.getOrNull()
    }

    val httpClient: HttpClient by lazy {
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(12))
            .proxy(detectSystemProxySelector())
            .executor(
                Executors.newCachedThreadPool { r ->
                    Thread(r, "md3l-http").apply { isDaemon = true }
                }
            )
            .build()
    }

    data class AdaptiveDownloadOptions(
        val initialThreads: Int = 4,
        val minThreads: Int = 2,
        val maxThreads: Int = 16,
        val connectTimeoutSec: Long = 12,
        val readTimeoutSec: Long = 30,
        val stallTimeoutMs: Long = 9_000,
        val rampIntervalMs: Long = 1_000,
        val maxRetriesPerBlock: Int = 4,
        val userAgent: String = "MD3L/2.0"
    )

    data class DownloadProgress(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val speedBytesPerSec: Long,
        val activeThreads: Int
    )

    data class ProbeInfo(
        val totalBytes: Long,
        val supportsRange: Boolean,
        val finalUrl: String,
        val contentType: String = ""
    )

    private data class ByteBlock(
        val start: Long,
        val end: Long,
        val attempt: Int = 0
    )

    private class InflightBlock(
        val id: Int,
        val start: Long,
        @Volatile var end: Long,
        val currentOffset: AtomicLong,
        val lastProgressAt: AtomicLong = AtomicLong(System.currentTimeMillis()),
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        @Volatile var workerThread: Thread? = null,
        @Volatile var activeStream: java.io.InputStream? = null,
    ) {
        fun abort() {
            cancelled.set(true)
            runCatching { activeStream?.close() }
            workerThread?.interrupt()
        }

        fun remaining(): Long = max(0L, end - currentOffset.get() + 1L)
    }

    fun fetchText(
        url: String,
        timeoutSec: Long = 15,
        headers: Map<String, String> = emptyMap()
    ): String {
        val reqBuilder = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(timeoutSec))
            .header("User-Agent", "MD3L/2.0")
            .GET()
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        val resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
        if (resp.statusCode() !in 200..299) {
            throw IOException("HTTP ${resp.statusCode()} for $url")
        }
        return resp.body()
    }

    fun fetchBytes(
        url: String,
        timeoutSec: Long = 20,
        headers: Map<String, String> = emptyMap()
    ): ByteArray {
        val reqBuilder = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(timeoutSec))
            .header("User-Agent", "MD3L/2.0")
            .GET()
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        val resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofByteArray())
        if (resp.statusCode() !in 200..299) {
            throw IOException("HTTP ${resp.statusCode()} for $url")
        }
        return resp.body()
    }

    fun probe(url: String, timeoutSec: Long = 10, userAgent: String = "MD3L/2.0"): ProbeInfo {
        val rangeReq = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(timeoutSec))
            .header("User-Agent", userAgent)
            .header("Range", "bytes=0-0")
            .GET()
            .build()
        try {
            val resp = httpClient.send(rangeReq, HttpResponse.BodyHandlers.discarding())
            val finalUrl = resp.uri()?.toString() ?: url
            val ct = resp.headers().firstValue("Content-Type").orElse("")
            if (resp.statusCode() == 206) {
                val contentRange = resp.headers().firstValue("Content-Range").orElse("")
                val total = contentRange.substringAfter('/', "").trim().toLongOrNull()
                    ?: resp.headers().firstValueAsLong("Content-Length").let { if (it.isPresent) it.asLong else -1L }
                if (total > 0) {
                    return ProbeInfo(totalBytes = total, supportsRange = true, finalUrl = finalUrl, contentType = ct)
                }
            } else if (resp.statusCode() in 200..299) {
                val len = resp.headers().firstValueAsLong("Content-Length").let { if (it.isPresent) it.asLong else -1L }
                val acceptRanges = resp.headers().firstValue("Accept-Ranges").orElse("").equals("bytes", ignoreCase = true)
                return ProbeInfo(totalBytes = len, supportsRange = acceptRanges && len > 0, finalUrl = finalUrl, contentType = ct)
            }
        } catch (_: Exception) {
        }

        val headReq = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(timeoutSec))
            .header("User-Agent", userAgent)
            .method("HEAD", HttpRequest.BodyPublishers.noBody())
            .build()
        val resp = httpClient.send(headReq, HttpResponse.BodyHandlers.discarding())
        val finalUrl = resp.uri()?.toString() ?: url
        val ct = resp.headers().firstValue("Content-Type").orElse("")
        val len = resp.headers().firstValueAsLong("Content-Length").let { if (it.isPresent) it.asLong else -1L }
        val acceptRanges = resp.headers().firstValue("Accept-Ranges").orElse("").equals("bytes", ignoreCase = true)
        return ProbeInfo(totalBytes = len, supportsRange = acceptRanges && len > 0, finalUrl = finalUrl, contentType = ct)
    }

    fun measureLatencyMs(url: String, timeoutSec: Long = 4): Long {
        val start = System.nanoTime()
        return try {
            val req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSec))
                .header("User-Agent", "MD3L/2.0")
                .header("Range", "bytes=0-0")
                .GET()
                .build()
            val resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding())
            if (resp.statusCode() in 200..399 || resp.statusCode() == 416) {
                max(1L, (System.nanoTime() - start) / 1_000_000L)
            } else {
                Long.MAX_VALUE
            }
        } catch (_: Exception) {
            Long.MAX_VALUE
        }
    }

    fun download(
        url: String,
        destFile: File,
        options: AdaptiveDownloadOptions = AdaptiveDownloadOptions(),
        preservePartOnCancel: Boolean = false,
        isCancelled: () -> Boolean = { false },
        onProgress: ((DownloadProgress) -> Unit)? = null
    ) {
        downloadFromCandidates(
            candidateUrls = listOf(url),
            destFile = destFile,
            options = options,
            preservePartOnCancel = preservePartOnCancel,
            isCancelled = isCancelled,
            onProgress = onProgress
        )
    }

    fun downloadFromCandidates(
        candidateUrls: List<String>,
        destFile: File,
        options: AdaptiveDownloadOptions = AdaptiveDownloadOptions(),
        expectedMd5: String? = null,
        preservePartOnCancel: Boolean = false,
        isCancelled: () -> Boolean = { false },
        onProgress: ((DownloadProgress) -> Unit)? = null
    ) {
        val urls = candidateUrls.distinct().filter { it.isNotBlank() }
        require(urls.isNotEmpty()) { "下载 URL 列表不能为空" }

        destFile.parentFile?.mkdirs()
        val partFile = File(destFile.parentFile, "${destFile.name}.part")

        var lastError: Throwable? = null
        for (candidate in urls) {
            if (isCancelled()) throw IOException("下载已取消")
            try {
                val probeInfo = runCatching { probe(candidate, options.connectTimeoutSec, options.userAgent) }
                    .getOrElse { ProbeInfo(-1L, false, candidate) }

                val effectiveUrl = probeInfo.finalUrl.ifBlank { candidate }
                val canResumeSingle = partFile.isFile && partFile.length() > 0 && probeInfo.supportsRange
                if (canResumeSingle || !probeInfo.supportsRange || probeInfo.totalBytes < 2L * 1024L * 1024L || options.maxThreads <= 1) {
                    downloadSingleStream(
                        url = effectiveUrl,
                        partFile = partFile,
                        knownTotal = probeInfo.totalBytes,
                        supportsRange = probeInfo.supportsRange,
                        options = options,
                        isCancelled = isCancelled,
                        onProgress = onProgress,
                    )
                } else {
                    try {
                        downloadAdaptiveRanges(effectiveUrl, partFile, probeInfo.totalBytes, options, isCancelled, onProgress)
                    } catch (rangeErr: Throwable) {
                        if (isCancelled()) throw rangeErr
                        println("[MD3L-DL] 分片下载受阻 (${rangeErr.message})，回退单流断点下载")
                        partFile.delete()
                        downloadSingleStream(
                            url = effectiveUrl,
                            partFile = partFile,
                            knownTotal = probeInfo.totalBytes,
                            supportsRange = probeInfo.supportsRange,
                            options = options,
                            isCancelled = isCancelled,
                            onProgress = onProgress,
                        )
                    }
                }

                if (!expectedMd5.isNullOrBlank()) {
                    if (!verifyMd5(partFile, expectedMd5)) {
                        partFile.delete()
                        throw IOException("文件 MD5 校验失败 ($candidate)")
                    }
                }

                Files.move(
                    partFile.toPath(),
                    destFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
                return
            } catch (e: Throwable) {
                lastError = e
                if (isCancelled()) {
                    if (!preservePartOnCancel) partFile.delete()
                    throw e
                }
                if (!preservePartOnCancel) partFile.delete()
            }
        }
        throw lastError ?: IOException("所有下载源均失败")
    }

    private fun downloadSingleStream(
        url: String,
        partFile: File,
        knownTotal: Long,
        supportsRange: Boolean = false,
        options: AdaptiveDownloadOptions,
        isCancelled: () -> Boolean,
        onProgress: ((DownloadProgress) -> Unit)?
    ) {
        val existingBytes = if (supportsRange && partFile.isFile) partFile.length() else 0L
        val resumeOffset = if (existingBytes > 0 && (knownTotal <= 0 || existingBytes < knownTotal)) existingBytes else 0L

        val reqBuilder = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(options.readTimeoutSec))
            .header("User-Agent", options.userAgent)
            .GET()
        if (resumeOffset > 0L) {
            reqBuilder.header("Range", "bytes=$resumeOffset-")
        }

        val resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream())
        if (resp.statusCode() !in 200..299) {
            throw IOException("HTTP ${resp.statusCode()} for $url")
        }

        val isPartial = resp.statusCode() == 206 && resumeOffset > 0L
        val startOffset = if (isPartial) resumeOffset else 0L
        val contentLen = resp.headers().firstValueAsLong("Content-Length")
            .let { if (it.isPresent && it.asLong > 0) it.asLong else -1L }
        val total = when {
            knownTotal > 0 -> knownTotal
            contentLen > 0 -> startOffset + contentLen
            else -> -1L
        }

        val buf = ByteArray(64 * 1024)
        var downloaded = startOffset
        var lastEmit = 0L
        var lastSpeedSampleTime = System.currentTimeMillis()
        var lastSpeedBytes = startOffset
        var ewmaSpeed = 0.0
        val lastProgressAt = AtomicLong(System.currentTimeMillis())
        val streamDone = AtomicBoolean(false)
        val input = resp.body()
        val callerThread = Thread.currentThread()

        val watchdog = Thread({
            while (!streamDone.get()) {
                try {
                    Thread.sleep(400)
                } catch (_: InterruptedException) {
                    break
                }
                if (streamDone.get()) break
                val timedOut = System.currentTimeMillis() - lastProgressAt.get() > options.stallTimeoutMs
                if (isCancelled() || timedOut) {
                    runCatching { input.close() }
                    callerThread.interrupt()
                    break
                }
            }
        }, "md3l-stream-watchdog").apply { isDaemon = true; start() }

        try {
            input.use { stream ->
                val openOpts = if (isPartial) {
                    arrayOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                } else {
                    arrayOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
                }
                FileChannel.open(partFile.toPath(), *openOpts).use { ch ->
                    if (isPartial) ch.position(startOffset)
                    while (true) {
                        if (isCancelled()) throw IOException("下载已取消")
                        val n = stream.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        val bb = ByteBuffer.wrap(buf, 0, n)
                        while (bb.hasRemaining()) ch.write(bb)
                        downloaded += n
                        lastProgressAt.set(System.currentTimeMillis())

                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 120) {
                            val dt = max(1L, now - lastSpeedSampleTime)
                            val instant = ((downloaded - lastSpeedBytes) * 1000.0) / dt
                            ewmaSpeed = if (ewmaSpeed <= 0.0) instant else ewmaSpeed * 0.65 + instant * 0.35
                            lastSpeedSampleTime = now
                            lastSpeedBytes = downloaded
                            lastEmit = now
                            onProgress?.invoke(DownloadProgress(downloaded, total, ewmaSpeed.toLong(), 1))
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            if (isCancelled()) throw IOException("下载已取消", e)
            if (System.currentTimeMillis() - lastProgressAt.get() > options.stallTimeoutMs) {
                throw IOException("下载流停滞超时 (${options.stallTimeoutMs / 1000}s 无数据)", e)
            }
            throw e
        } finally {
            streamDone.set(true)
            watchdog.interrupt()
            Thread.interrupted()
        }
        onProgress?.invoke(DownloadProgress(downloaded, if (total > 0) total else downloaded, ewmaSpeed.toLong(), 1))
    }

    private fun downloadAdaptiveRanges(
        url: String,
        partFile: File,
        totalBytes: Long,
        options: AdaptiveDownloadOptions,
        isCancelled: () -> Boolean,
        onProgress: ((DownloadProgress) -> Unit)?
    ) {
        val targetBlockSize = (totalBytes / 48L).coerceIn(1L * 1024L * 1024L, 16L * 1024L * 1024L)

        FileChannel.open(
            partFile.toPath(),
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING
        ).use { channel ->
            channel.truncate(totalBytes)

            val pendingBlocks = ConcurrentLinkedQueue<ByteBlock>()
            var pos = 0L
            while (pos < totalBytes) {
                val end = min(totalBytes - 1L, pos + targetBlockSize - 1L)
                pendingBlocks.add(ByteBlock(pos, end))
                pos = end + 1L
            }

            val inflight = ConcurrentHashMap<Int, InflightBlock>()
            val blockIdGen = AtomicInteger(0)
            val downloadedBytes = AtomicLong(0L)
            val activeWorkers = AtomicInteger(0)
            val desiredThreads = AtomicInteger(options.initialThreads.coerceIn(options.minThreads, options.maxThreads))
            val fatalError = AtomicBoolean(false)
            val firstError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
            val allDone = CountDownLatch(1)

            val executor = Executors.newCachedThreadPool { r ->
                Thread(r, "md3l-dl-worker").apply { isDaemon = true }
            }

            fun checkFinished() {
                if (fatalError.get() || isCancelled()) {
                    allDone.countDown()
                    return
                }
                if (pendingBlocks.isEmpty() && inflight.isEmpty() && downloadedBytes.get() >= totalBytes) {
                    allDone.countDown()
                }
            }

            fun stealTailIfNeeded(): ByteBlock? {
                val direct = pendingBlocks.poll()
                if (direct != null) return direct
                var candidate: InflightBlock? = null
                var maxRem = 0L
                for (block in inflight.values) {
                    if (block.cancelled.get()) continue
                    val rem = block.remaining()
                    if (rem > 512L * 1024L && rem > maxRem) {
                        maxRem = rem
                        candidate = block
                    }
                }
                if (candidate == null) return null
                synchronized(candidate) {
                    val cur = candidate.currentOffset.get()
                    val origEnd = candidate.end
                    if (origEnd - cur < 512L * 1024L) return null
                    val splitPoint = cur + (origEnd - cur) / 2L
                    if (splitPoint >= origEnd) return null
                    candidate.end = splitPoint
                    return ByteBlock(splitPoint + 1L, origEnd)
                }
            }

            fun spawnWorkerIfNeeded() {
                while (activeWorkers.get() < desiredThreads.get() &&
                    !fatalError.get() &&
                    !isCancelled() &&
                    downloadedBytes.get() < totalBytes
                ) {
                    if (pendingBlocks.isEmpty() && inflight.values.none { it.remaining() > 512L * 1024L }) {
                        break
                    }
                    activeWorkers.incrementAndGet()
                    executor.submit {
                        try {
                            val buffer = ByteArray(64 * 1024)
                            while (!fatalError.get() && !isCancelled()) {
                                val block = stealTailIfNeeded() ?: break
                                val id = blockIdGen.incrementAndGet()
                                val tracker = InflightBlock(
                                    id = id,
                                    start = block.start,
                                    end = block.end,
                                    currentOffset = AtomicLong(block.start),
                                    workerThread = Thread.currentThread()
                                )
                                inflight[id] = tracker
                                try {
                                    streamBlock(
                                        url = url,
                                        channel = channel,
                                        tracker = tracker,
                                        buffer = buffer,
                                        options = options,
                                        isCancelled = { isCancelled() || fatalError.get() || tracker.cancelled.get() },
                                        onBytesWritten = { delta -> downloadedBytes.addAndGet(delta) }
                                    )
                                } catch (e: Throwable) {
                                    val cur = tracker.currentOffset.get()
                                    val remEnd = tracker.end
                                    if (!fatalError.get() && !isCancelled()) {
                                        if (block.attempt < options.maxRetriesPerBlock && cur <= remEnd) {
                                            pendingBlocks.add(ByteBlock(cur, remEnd, block.attempt + 1))
                                        } else {
                                            firstError.compareAndSet(null, e)
                                            fatalError.set(true)
                                        }
                                    }
                                } finally {
                                    inflight.remove(id)
                                }
                            }
                        } finally {
                            activeWorkers.decrementAndGet()
                            checkFinished()
                        }
                    }
                }
            }

            try {
                spawnWorkerIfNeeded()
                var lastTick = System.currentTimeMillis()
                var lastBytes = 0L
                var prevWindowSpeed = 0.0
                var ewmaSpeed = 0.0
                var lastRampTime = lastTick

                while (allDone.getCount() > 0L) {
                    if (isCancelled()) {
                        fatalError.set(true)
                        allDone.countDown()
                        break
                    }
                    allDone.await(150, TimeUnit.MILLISECONDS)

                    val now = System.currentTimeMillis()
                    val curBytes = downloadedBytes.get()
                    val dt = max(1L, now - lastTick)
                    val instantSpeed = ((curBytes - lastBytes) * 1000.0) / dt
                    ewmaSpeed = if (ewmaSpeed <= 0.0) instantSpeed else ewmaSpeed * 0.65 + instantSpeed * 0.35
                    lastTick = now
                    lastBytes = curBytes

                    for (tracker in inflight.values) {
                        if (!tracker.cancelled.get() && (isCancelled() || now - tracker.lastProgressAt.get() > options.stallTimeoutMs)) {
                            tracker.abort()
                        }
                    }

                    if (now - lastRampTime >= options.rampIntervalMs) {
                        val curDesired = desiredThreads.get()
                        val remainingWork = totalBytes - curBytes
                        if (curDesired < options.maxThreads && remainingWork > targetBlockSize) {
                            val improved = prevWindowSpeed <= 0.0 || ewmaSpeed >= prevWindowSpeed * 1.08 || curDesired < 4
                            if (improved) {
                                val next = min(options.maxThreads, max(curDesired + 1, curDesired * 2))
                                desiredThreads.set(next)
                            }
                        }
                        prevWindowSpeed = ewmaSpeed
                        lastRampTime = now
                    }

                    spawnWorkerIfNeeded()
                    checkFinished()
                    onProgress?.invoke(
                        DownloadProgress(
                            downloadedBytes = min(curBytes, totalBytes),
                            totalBytes = totalBytes,
                            speedBytesPerSec = ewmaSpeed.toLong(),
                            activeThreads = max(1, activeWorkers.get())
                        )
                    )
                }

                if (isCancelled()) throw IOException("下载已取消")
                firstError.get()?.let { throw it }
                if (downloadedBytes.get() < totalBytes) {
                    throw IOException("文件下载不完整 (${downloadedBytes.get()} / $totalBytes)")
                }
                onProgress?.invoke(DownloadProgress(totalBytes, totalBytes, ewmaSpeed.toLong(), max(1, activeWorkers.get())))
            } finally {
                fatalError.set(true)
                inflight.values.forEach { it.abort() }
                executor.shutdownNow()
            }
        }
    }

    private fun streamBlock(
        url: String,
        channel: FileChannel,
        tracker: InflightBlock,
        buffer: ByteArray,
        options: AdaptiveDownloadOptions,
        isCancelled: () -> Boolean,
        onBytesWritten: (Long) -> Unit
    ) {
        val start = tracker.currentOffset.get()
        val endSnapshot = tracker.end
        if (start > endSnapshot) return

        val req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(options.readTimeoutSec))
            .header("User-Agent", options.userAgent)
            .header("Range", "bytes=$start-$endSnapshot")
            .GET()
            .build()

        val resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream())
        if (resp.statusCode() !in 200..299) {
            throw IOException("Range HTTP ${resp.statusCode()}")
        }

        resp.body().use { input ->
            tracker.activeStream = input
            try {
                while (!isCancelled()) {
                    val activeEnd = tracker.end
                    val pos = tracker.currentOffset.get()
                    if (pos > activeEnd) break

                    val maxToRead = min(buffer.size.toLong(), activeEnd - pos + 1L).toInt()
                    val n = input.read(buffer, 0, maxToRead)
                    if (n < 0) break
                    if (n == 0) continue

                    val bb = ByteBuffer.wrap(buffer, 0, n)
                    var writePos = pos
                    while (bb.hasRemaining()) {
                        val written = channel.write(bb, writePos)
                        writePos += written
                    }
                    tracker.currentOffset.addAndGet(n.toLong())
                    tracker.lastProgressAt.set(System.currentTimeMillis())
                    onBytesWritten(n.toLong())
                }
            } finally {
                tracker.activeStream = null
            }
        }

        val finalPos = tracker.currentOffset.get()
        if (finalPos <= tracker.end && !isCancelled()) {
            throw IOException("Range 流提前结束: $finalPos <= ${tracker.end}")
        }
    }

    fun verifyMd5(file: File, expectedMd5: String): Boolean {
        val expected = expectedMd5.trim().lowercase()
        if (expected.isEmpty()) return true
        val md = MessageDigest.getInstance("MD5")
        val buf = ByteArray(1024 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        val actual = md.digest().joinToString("") { "%02x".format(it) }
        return actual == expected
    }
}

/**
 * GitHub mirror selector & concurrent racer mirroring BedrockBoot's SourceList + GithubSourceSelector.
 * Uses parallel probing across direct + mirror prefixes so slow/blocked mirrors never add 12-30s timeouts.
 */
object GithubMirrorDownloader {

    private val mirrors = listOf(
        "",
        "https://github1.roundstudio.top/",
        "https://gh-proxy.com/",
        "https://gh-proxy.net/",
        "https://gh-proxy.org/",
        "https://gitproxy.click/",
        "https://gh.tianpao.top/",
    )

    @Volatile
    private var bestPrefix: String? = null
    @Volatile
    private var bestPrefixAt = 0L
    private const val BEST_PREFIX_TTL_MS = 10 * 60 * 1000L

    fun buildCandidateUrls(rawUrl: String): List<String> {
        val trimmed = rawUrl.trim()
        val isGithub = trimmed.startsWith("https://github.com/") ||
            trimmed.startsWith("https://raw.githubusercontent.com/") ||
            trimmed.startsWith("https://objects.githubusercontent.com/") ||
            trimmed.startsWith("https://gist.githubusercontent.com/")
        if (!isGithub) return listOf(trimmed)

        val orderedPrefixes = buildList {
            bestPrefix?.let { if (System.currentTimeMillis() - bestPrefixAt < BEST_PREFIX_TTL_MS) add(it) }
            addAll(mirrors)
        }.distinct()
        return orderedPrefixes.map { prefix -> if (prefix.isEmpty()) trimmed else "$prefix$trimmed" }
    }

    /**
     * Concurrently probes a URL across all mirrors to pick the fastest reachable mirror right now.
     */
    private fun selectOrderedUrlsFast(rawUrl: String): List<String> {
        val candidates = buildCandidateUrls(rawUrl)
        if (candidates.size <= 1) return candidates
        val cached = bestPrefix
        if (cached != null && System.currentTimeMillis() - bestPrefixAt < BEST_PREFIX_TTL_MS) {
            return candidates
        }

        val pool = Executors.newFixedThreadPool(min(8, candidates.size)) { r ->
            Thread(r, "md3l-mirror-probe").apply { isDaemon = true }
        }
        try {
            val start = System.nanoTime()
            val results = ConcurrentHashMap<String, Long>()
            val latch = CountDownLatch(1)
            for (c in candidates) {
                pool.submit {
                    val ms = BedrockAdaptiveDownloader.measureLatencyMs(c, timeoutSec = 4)
                    if (ms < Long.MAX_VALUE) {
                        results[c] = (System.nanoTime() - start) / 1_000_000L
                        latch.countDown()
                    }
                }
            }
            // Wait up to 3.5s for the fastest mirror to answer
            latch.await(3_500, TimeUnit.MILLISECONDS)
            Thread.sleep(150) // allow a brief window to collect other quick responses
            val fastest = results.entries.minByOrNull { it.value }?.key
            if (fastest != null) {
                val matchedPrefix = mirrors.firstOrNull { p ->
                    p.isNotEmpty() && fastest.startsWith(p)
                } ?: ""
                bestPrefix = matchedPrefix
                bestPrefixAt = System.currentTimeMillis()
                return (listOf(fastest) + results.keys.sortedBy { results[it] } + candidates).distinct()
            }
        } catch (_: Exception) {
        } finally {
            pool.shutdownNow()
        }
        return candidates
    }

    fun fetchText(rawUrl: String, timeoutSec: Long = 10): String {
        val candidates = selectOrderedUrlsFast(rawUrl)
        var lastErr: Throwable? = null
        for (url in candidates) {
            try {
                val text = BedrockAdaptiveDownloader.fetchText(url, timeoutSec)
                val head = text.trimStart().take(32).lowercase()
                if ((head.startsWith("<!doctype") || head.startsWith("<html")) &&
                    !rawUrl.endsWith(".html", ignoreCase = true)
                ) {
                    throw IOException("镜像返回 HTML 错误页: $url")
                }
                return text
            } catch (e: Throwable) {
                lastErr = e
            }
        }
        throw lastErr ?: IOException("GitHub 资源获取失败: $rawUrl")
    }

    fun raceFirstText(rawUrls: List<String>, timeoutSec: Long = 10): Pair<String, String> {
        val allCandidates = rawUrls.flatMap { raw -> selectOrderedUrlsFast(raw).map { it to raw } }
        val pool = Executors.newFixedThreadPool(min(10, max(2, allCandidates.size))) { r ->
            Thread(r, "md3l-gh-race").apply { isDaemon = true }
        }
        try {
            val tasks = allCandidates.map { (candidateUrl, originalUrl) ->
                Callable<Pair<String, String>> {
                    val text = BedrockAdaptiveDownloader.fetchText(candidateUrl, timeoutSec)
                    val head = text.trimStart().take(32).lowercase()
                    if (head.startsWith("<!doctype") || head.startsWith("<html")) {
                        throw IOException("镜像返回 HTML 错误页")
                    }
                    originalUrl to text
                }
            }
            return pool.invokeAny(tasks, timeoutSec + 3, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }

    fun downloadBytes(rawUrl: String, timeoutSec: Long = 15): ByteArray {
        val candidates = selectOrderedUrlsFast(rawUrl)
        var lastErr: Throwable? = null
        for (url in candidates) {
            try {
                val bytes = BedrockAdaptiveDownloader.fetchBytes(url, timeoutSec)
                if (bytes.size >= 15) {
                    val prefix = String(bytes, 0, min(32, bytes.size), Charsets.UTF_8).trimStart().lowercase()
                    if (prefix.startsWith("<!doctype") || prefix.startsWith("<html")) {
                        throw IOException("镜像返回 HTML 错误页: $url")
                    }
                }
                return bytes
            } catch (e: Throwable) {
                lastErr = e
            }
        }
        throw lastErr ?: IOException("GitHub 字节下载失败: $rawUrl")
    }

    fun downloadFile(
        rawUrl: String,
        destFile: File,
        expectedMagic: String? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: ((BedrockAdaptiveDownloader.DownloadProgress) -> Unit)? = null
    ) {
        val candidates = selectOrderedUrlsFast(rawUrl)
        var lastErr: Throwable? = null
        for (url in candidates) {
            if (isCancelled()) throw IOException("下载已取消")
            try {
                BedrockAdaptiveDownloader.download(
                    url = url,
                    destFile = destFile,
                    isCancelled = isCancelled,
                    onProgress = onProgress
                )
                if (!validateMagic(destFile, expectedMagic)) {
                    destFile.delete()
                    throw IOException("文件头校验失败 ($expectedMagic): $url")
                }
                return
            } catch (e: Throwable) {
                lastErr = e
                destFile.delete()
            }
        }
        throw lastErr ?: IOException("GitHub 文件下载失败: $rawUrl")
    }

    private fun validateMagic(file: File, expectedMagic: String?): Boolean {
        if (!file.exists() || file.length() < 4L) return false
        val header = ByteArray(16)
        file.inputStream().use { it.read(header) }
        val textPrefix = String(header, Charsets.UTF_8).trimStart().lowercase()
        if (textPrefix.startsWith("<!doctype") || textPrefix.startsWith("<html")) return false
        return when (expectedMagic?.uppercase()) {
            "MZ" -> header[0] == 'M'.code.toByte() && header[1] == 'Z'.code.toByte()
            "PK" -> header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()
            else -> true
        }
    }
}
