package launcher.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

object ResourceDownloadManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val bedrockPausedFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val bedrockCancelledFlags = ConcurrentHashMap<String, AtomicBoolean>()

    data class BedrockPackageEntry(
        val url: String,
        val fileName: String,
    )

    fun enqueueBedrockPackage(
        taskName: String,
        files: List<BedrockPackageEntry>,
        contentType: String = "",
        targetVersion: LocalVersion? = null,
        minecraftDir: String = "",
        onProgress: (Float) -> Unit = {},
        onComplete: (Result<String>) -> Unit = {},
    ): String {
        val validFiles = files.filter { it.url.isNotBlank() }
        val taskId = "cf_bedrock_${taskName.hashCode()}_${System.currentTimeMillis()}"
        val workDir = File(LauncherDirs.dataDir, "temp/cf_dl/$taskId").apply { mkdirs() }
        val pausedFlag = AtomicBoolean(false)
        val cancelledFlag = AtomicBoolean(false)
        bedrockPausedFlags[taskId] = pausedFlag
        bedrockCancelledFlags[taskId] = cancelledFlag

        DownloadHub.prepareTask(taskId)
        DownloadHub.upsert(
            DownloadHub.HubTask(
                id = taskId,
                name = taskName,
                type = DownloadHub.TaskType.ResourceDownload,
                step = "准备下载 (${validFiles.size} 个文件)...",
                fraction = 0.02f,
            )
        )

        var lastFraction = 0.02f

        fun startOrResumeWorker() {
            if (cancelledFlag.get() || DownloadHub.isCancelled(taskId)) return
            pausedFlag.set(false)
            DownloadHub.prepareTask(taskId)

            val job = scope.launch {
                try {
                    val settings = AppSettings.load()
                    val effectiveMcDir = minecraftDir.ifBlank { settings.minecraftDir }
                    val inst = targetVersion ?: BedrockPackAndWorldManager.resolveDefaultBedrockInstance(effectiveMcDir)
                    val versionHint = inst?.let { " → ${it.id}" } ?: ""

                    val importedLabels = mutableListOf<String>()
                    validFiles.forEachIndexed { idx, entry ->
                        if (cancelledFlag.get() || pausedFlag.get() || DownloadHub.isCancelled(taskId)) {
                            throw CancellationException("任务已暂停或取消")
                        }
                        val dest = File(workDir, entry.fileName.ifBlank { "bedrock_pkg_${idx}.mcaddon" })
                        if (!(dest.isFile && dest.length() > 0L)) {
                            DownloadHub.upsert(
                                DownloadHub.HubTask(
                                    id = taskId,
                                    name = "$taskName (${entry.fileName})",
                                    type = DownloadHub.TaskType.ResourceDownload,
                                    step = "下载中 (${idx + 1}/${validFiles.size})...",
                                    fraction = lastFraction,
                                )
                            )
                            BedrockAdaptiveDownloader.download(
                                url = entry.url,
                                destFile = dest,
                                options = BedrockAdaptiveDownloader.AdaptiveDownloadOptions(initialThreads = 2, maxThreads = 6),
                                preservePartOnCancel = true,
                                isCancelled = { cancelledFlag.get() || pausedFlag.get() || DownloadHub.isCancelled(taskId) },
                            ) { prog ->
                                val base = idx.toFloat() / validFiles.size.coerceAtLeast(1)
                                val stepFrac = if (prog.totalBytes > 0) (prog.downloadedBytes.toFloat() / prog.totalBytes).coerceIn(0f, 1f) else 0.5f
                                val totalFrac = (base + stepFrac / validFiles.size.coerceAtLeast(1)) * 0.9f
                                lastFraction = totalFrac
                                onProgress(totalFrac)
                                DownloadHub.upsert(
                                    DownloadHub.HubTask(
                                        id = taskId,
                                        name = "$taskName (${entry.fileName})",
                                        type = DownloadHub.TaskType.ResourceDownload,
                                        step = "下载中 ${prog.downloadedBytes / 1024} KB · ${"%.1f".format(prog.speedBytesPerSec / 1024.0)} KB/s",
                                        fraction = totalFrac,
                                    )
                                )
                            }
                        }

                        if (cancelledFlag.get() || pausedFlag.get() || DownloadHub.isCancelled(taskId)) {
                            throw CancellationException("任务已暂停或取消")
                        }

                        if (inst != null) {
                            val res = BedrockPackAndWorldManager.analyzeAndImportArchive(
                                archiveFile = dest,
                                versionId = inst.id,
                                versionDir = File(inst.versionDir),
                                minecraftDir = effectiveMcDir,
                                contentTypeHint = contentType,
                            )
                            res.items.forEach { importedLabels += "${it.kind.label}:${it.name}" }
                        } else {
                            val fallback = File(LauncherDirs.dataDir, "downloads/${dest.name}").apply { parentFile?.mkdirs() }
                            dest.copyTo(fallback, overwrite = true)
                            importedLabels += fallback.name
                        }
                    }

                    val finalMsg = if (inst != null) {
                        "✓ 已下载并自动导入 (${importedLabels.joinToString("、")})$versionHint"
                    } else {
                        "已保存到 data/downloads（未检测到基岩版实例，无法自动导入）"
                    }
                    onProgress(1f)
                    DownloadHub.upsert(
                        DownloadHub.HubTask(
                            id = taskId,
                            name = taskName,
                            type = DownloadHub.TaskType.ResourceDownload,
                            status = DownloadHub.TaskStatus.Done,
                            step = if (inst != null) "✓ 已自动导入 (${importedLabels.size})$versionHint" else "已保存到 MD3L downloads 目录",
                            fraction = 1f,
                        )
                    )
                    workDir.deleteRecursively()
                    bedrockPausedFlags.remove(taskId)
                    bedrockCancelledFlags.remove(taskId)
                    onComplete(Result.success(finalMsg))
                } catch (_: CancellationException) {
                    if (cancelledFlag.get() || DownloadHub.isCancelled(taskId)) {
                        workDir.deleteRecursively()
                        bedrockPausedFlags.remove(taskId)
                        bedrockCancelledFlags.remove(taskId)
                        onComplete(Result.failure(CancellationException("下载已取消")))
                    } else if (pausedFlag.get()) {
                        DownloadHub.upsert(
                            DownloadHub.HubTask(
                                id = taskId,
                                name = taskName,
                                type = DownloadHub.TaskType.ResourceDownload,
                                status = DownloadHub.TaskStatus.Paused,
                                step = "已暂停，点击继续按钮恢复下载",
                                fraction = lastFraction,
                            )
                        )
                    }
                } catch (e: Throwable) {
                    if (cancelledFlag.get() || DownloadHub.isCancelled(taskId)) {
                        workDir.deleteRecursively()
                        bedrockPausedFlags.remove(taskId)
                        bedrockCancelledFlags.remove(taskId)
                        onComplete(Result.failure(CancellationException("下载已取消")))
                    } else if (pausedFlag.get()) {
                        DownloadHub.upsert(
                            DownloadHub.HubTask(
                                id = taskId,
                                name = taskName,
                                type = DownloadHub.TaskType.ResourceDownload,
                                status = DownloadHub.TaskStatus.Paused,
                                step = "已暂停，点击继续按钮恢复下载",
                                fraction = lastFraction,
                            )
                        )
                    } else {
                        workDir.deleteRecursively()
                        DownloadHub.upsert(
                            DownloadHub.HubTask(
                                id = taskId,
                                name = taskName,
                                type = DownloadHub.TaskType.ResourceDownload,
                                status = DownloadHub.TaskStatus.Error,
                                step = "下载/导入失败: ${e.message}",
                                error = e.message ?: "",
                                fraction = 0f,
                            )
                        )
                        bedrockPausedFlags.remove(taskId)
                        bedrockCancelledFlags.remove(taskId)
                        onComplete(Result.failure(e))
                    }
                } finally {
                    jobs.remove(taskId)
                }
            }
            jobs[taskId] = job
        }

        DownloadHub.registerControls(
            id = taskId,
            onPause = {
                pausedFlag.set(true)
                jobs[taskId]?.cancel(CancellationException("用户暂停"))
                DownloadHub.upsert(
                    DownloadHub.HubTask(
                        id = taskId,
                        name = taskName,
                        type = DownloadHub.TaskType.ResourceDownload,
                        status = DownloadHub.TaskStatus.Paused,
                        step = "已暂停，点击继续按钮恢复下载",
                        fraction = lastFraction,
                    )
                )
            },
            onResume = {
                if (!cancelledFlag.get() && !DownloadHub.isCancelled(taskId)) {
                    startOrResumeWorker()
                }
            },
            onClose = {
                cancelledFlag.set(true)
                pausedFlag.set(false)
                jobs.remove(taskId)?.cancel(CancellationException("用户取消"))
                scope.launch { workDir.deleteRecursively() }
                bedrockPausedFlags.remove(taskId)
                bedrockCancelledFlags.remove(taskId)
            },
        )

        startOrResumeWorker()
        return taskId
    }

    fun launch(
        name: String,
        url: String,
        dest: File,
        size: Long = -1L,
        onFinished: (Boolean, File) -> Unit = { _, _ -> },
    ) {
        val taskId = "resource_${dest.absolutePath.hashCode()}_${System.currentTimeMillis()}"
        dest.parentFile?.mkdirs()
        if (dest.exists()) dest.delete()

        DownloadHub.upsert(DownloadHub.HubTask(
            id = taskId,
            name = name,
            type = DownloadHub.TaskType.ResourceDownload,
            step = "准备下载 ${dest.name}",
            fraction = 0f,
        ))

        fun pauseTask() {
            jobs[taskId]?.cancel(CancellationException("资源下载已暂停"))
            jobs.remove(taskId)
            DownloadHub.upsert(DownloadHub.HubTask(
                id = taskId,
                name = name,
                type = DownloadHub.TaskType.ResourceDownload,
                status = DownloadHub.TaskStatus.Paused,
                step = "已暂停，点击右侧继续按钮恢复下载",
                fraction = if (size > 0 && dest.exists()) (dest.length().toFloat() / size).coerceIn(0f, 1f) else 0f,
            ))
        }

        fun closeTask() {
            jobs[taskId]?.cancel(CancellationException("资源下载已关闭"))
            jobs.remove(taskId)
            dest.delete()
            DownloadHub.remove(taskId)
        }

        DownloadHub.registerControls(
            taskId,
            onPause = ::pauseTask,
            onResume = { launch(name, url, dest, size, onFinished) },
            onClose = ::closeTask,
        )

        val job = scope.launch {
            try {
                val ok = DownloadManager.downloadSingle(DownloadTask(url, dest, size = size)) { downloaded, total, speed ->
                    val fraction = if (total > 0) (downloaded.toFloat() / total).coerceIn(0f, 1f) else 0f
                    val mb = downloaded / 1_048_576.0
                    val totalText = if (total > 0) " / ${"%.1f".format(total / 1_048_576.0)} MB" else ""
                    val speedText = "${"%.1f".format(speed / 1_048_576.0)} MB/s"
                    DownloadHub.upsert(DownloadHub.HubTask(
                        id = taskId,
                        name = name,
                        type = DownloadHub.TaskType.ResourceDownload,
                        step = "下载中 ${"%.1f".format(mb)} MB$totalText · $speedText",
                        fraction = fraction,
                    ))
                }
                val valid = ok && dest.exists() && dest.length() > 0 && (size <= 0 || dest.length() >= size * 0.95)
                if (!valid) dest.delete()
                DownloadHub.upsert(DownloadHub.HubTask(
                    id = taskId,
                    name = name,
                    type = DownloadHub.TaskType.ResourceDownload,
                    status = if (valid) DownloadHub.TaskStatus.Done else DownloadHub.TaskStatus.Error,
                    step = if (valid) "下载完成: ${dest.name}" else "下载失败",
                    fraction = if (valid) 1f else 0f,
                    error = if (valid) "" else "下载失败或文件不完整",
                ))
                onFinished(valid, dest)
            } catch (_: CancellationException) {
                onFinished(false, dest)
            } catch (e: Exception) {
                dest.delete()
                DownloadHub.upsert(DownloadHub.HubTask(
                    id = taskId,
                    name = name,
                    type = DownloadHub.TaskType.ResourceDownload,
                    status = DownloadHub.TaskStatus.Error,
                    step = "下载失败: ${e.message}",
                    error = e.message ?: "",
                ))
                onFinished(false, dest)
            } finally {
                jobs.remove(taskId)
            }
        }
        jobs[taskId] = job
    }
}
