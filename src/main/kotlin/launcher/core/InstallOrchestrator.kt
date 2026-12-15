package launcher.core

import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 全局 Java 版安装编排器 —— 统一维护单任务 ID、暂停/断点续传、取消清理与平滑多阶段进度。
 *
 * 同一版本多次点击恢复/重新下载会复用原有 taskId，不会单独新开一条任务。
 */
object InstallOrchestrator {

    private val globalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private class ManagedInstall(
        val taskId: String,
        val taskName: String,
        val req: InstallRequest,
        val pausedFlag: AtomicBoolean = AtomicBoolean(false),
        val cancelledFlag: AtomicBoolean = AtomicBoolean(false),
        @Volatile var job: Job? = null,
        @Volatile var lastFraction: Float = 0f,
        @Volatile var vanillaCompleted: Boolean = false,
    )

    private val installs = ConcurrentHashMap<String, ManagedInstall>()

    data class InstallRequest(
        val version: RemoteVersion,
        val minecraftDir: String,
        val customName: String,
        val maxThreads: Int,
        val javaPath: String = "java",
        val loaderType: String? = null,
        val loaderVersion: String? = null,
        val forgeBuild: Int = 0,
        val optifineVersion: String? = null,
    )

    fun canonicalTaskId(versionId: String, customName: String): String {
        val label = customName.trim().ifBlank { versionId.trim() }
        return "java_$label"
    }

    fun launch(req: InstallRequest) {
        val taskId = canonicalTaskId(req.version.id, req.customName)
        val existing = installs[taskId]
        if (existing != null) {
            if (existing.job?.isActive == true && !existing.pausedFlag.get()) {
                return
            }
            if (existing.pausedFlag.get() || DownloadHub.isPaused(taskId)) {
                resumeTask(taskId)
                return
            }
        }

        val taskName = "${req.customName.ifBlank { req.version.id }}${if (req.loaderType != null) " + ${req.loaderType}" else ""}"
        val managed = ManagedInstall(taskId = taskId, taskName = taskName, req = req)
        installs[taskId] = managed

        DownloadHub.prepareTask(taskId)
        DownloadHub.registerControls(
            id = taskId,
            onPause = { pauseTask(taskId) },
            onResume = { resumeTask(taskId) },
            onClose = { cancelTask(taskId) },
        )
        startOrResumeWorker(managed)
    }

    fun pauseTask(taskId: String) {
        val managed = installs[taskId] ?: return
        if (managed.cancelledFlag.get()) return
        managed.pausedFlag.set(true)
        managed.job?.cancel(CancellationException("安装已暂停"))
        DownloadManager.cancel()
        DownloadHub.upsert(
            DownloadHub.HubTask(
                id = taskId,
                name = managed.taskName,
                type = DownloadHub.TaskType.JavaVersion,
                status = DownloadHub.TaskStatus.Paused,
                step = "已暂停 (${(managed.lastFraction * 100).toInt().coerceIn(0, 99)}%) · 点击继续恢复安装",
                fraction = managed.lastFraction,
                targetVersionId = managed.req.version.id,
            )
        )
    }

    fun resumeTask(taskId: String) {
        val managed = installs[taskId] ?: return
        if (managed.cancelledFlag.get() || DownloadHub.isCancelled(taskId)) return
        if (managed.job?.isActive == true && !managed.pausedFlag.get()) return
        managed.pausedFlag.set(false)
        DownloadHub.prepareTask(taskId)
        DownloadHub.registerControls(
            id = taskId,
            onPause = { pauseTask(taskId) },
            onResume = { resumeTask(taskId) },
            onClose = { cancelTask(taskId) },
        )
        startOrResumeWorker(managed)
    }

    fun cancelTask(taskId: String) {
        val managed = installs.remove(taskId)
        if (managed != null) {
            managed.cancelledFlag.set(true)
            managed.pausedFlag.set(false)
            managed.job?.cancel(CancellationException("安装已取消"))
        }
        DownloadManager.cancel()
        DownloadHub.remove(taskId)
    }

    private fun startOrResumeWorker(managed: ManagedInstall) {
        val taskId = managed.taskId
        val req = managed.req
        val hasLoader = req.loaderType != null || req.optifineVersion != null
        val vanillaCeiling = if (hasLoader) 0.65f else 1.0f

        val job = globalScope.launch {
            fun reportProgress(step: String, fraction: Float) {
                if (managed.pausedFlag.get() || managed.cancelledFlag.get() || DownloadHub.isCancelled(taskId)) return
                val clamped = fraction.coerceIn(managed.lastFraction, 1f)
                managed.lastFraction = clamped
                DownloadHub.upsert(
                    DownloadHub.HubTask(
                        id = taskId,
                        name = managed.taskName,
                        type = DownloadHub.TaskType.JavaVersion,
                        status = DownloadHub.TaskStatus.Running,
                        step = step,
                        fraction = clamped,
                        targetVersionId = req.version.id,
                    )
                )
            }

            val versionJsonCheck = java.io.File(req.minecraftDir, "versions/${req.customName}/${req.customName}.json")
            if (!managed.vanillaCompleted || !versionJsonCheck.isFile) {
                reportProgress("正在准备安装 ${req.version.id}…", managed.lastFraction.coerceAtLeast(0.01f))
                try {
                    VersionManifest.installVersion(
                        version = req.version,
                        minecraftDir = req.minecraftDir,
                        customName = req.customName,
                        maxThreads = req.maxThreads,
                        isPausedCheck = { managed.pausedFlag.get() },
                        onProgress = { step, frac ->
                            val mapped = (frac.coerceIn(0f, 1f) * vanillaCeiling)
                            reportProgress(step, mapped)
                        },
                    )
                    managed.vanillaCompleted = true
                } catch (_: CancellationException) {
                    if (!managed.pausedFlag.get() && !managed.cancelledFlag.get()) {
                        installs.remove(taskId)
                    }
                    return@launch
                } catch (e: Exception) {
                    if (managed.pausedFlag.get() || managed.cancelledFlag.get()) return@launch
                    installs.remove(taskId)
                    DownloadHub.upsert(
                        DownloadHub.HubTask(
                            id = taskId,
                            name = managed.taskName,
                            type = DownloadHub.TaskType.JavaVersion,
                            status = DownloadHub.TaskStatus.Error,
                            step = "安装失败: ${e.message ?: "未知错误"}",
                            error = e.message ?: "未知错误",
                            fraction = managed.lastFraction,
                            targetVersionId = req.version.id,
                        )
                    )
                    return@launch
                }
            } else {
                reportProgress("继续安装加载器 (${req.loaderType ?: "OptiFine"})…", managed.lastFraction.coerceAtLeast(0.68f))
            }

            if (managed.pausedFlag.get() || managed.cancelledFlag.get()) return@launch

            if (req.optifineVersion != null && req.loaderType == null) {
                reportProgress("原版完成，正在安装 OptiFine…", 0.7f)
                LoaderInstaller.resetProgress()
                val optifineMonitor = launch {
                    LoaderInstaller.progress.collect { lp ->
                        if (lp.isRunning && lp.loaderName == "OptiFine") {
                            val mapped = (0.72f + lp.fraction.coerceIn(0f, 1f) * 0.26f).coerceIn(0.72f, 0.98f)
                            reportProgress("OptiFine: ${lp.step}", mapped)
                        }
                    }
                }
                LoaderInstaller.beginOrchestratedSession()
                try {
                    val resolvedJava = withContext(Dispatchers.IO) {
                        JavaManager.resolveJavaForLaunch(req.version.id, req.javaPath) { msg ->
                            reportProgress("准备 Java: $msg", 0.74f)
                        }
                    }
                    LoaderInstaller.installOptiFine(
                        mcVersion = req.version.id,
                        optifineVersion = req.optifineVersion,
                        minecraftDir = req.minecraftDir,
                        baseVersionId = req.customName,
                        javaPath = resolvedJava,
                    )
                    optifineMonitor.cancel()
                    managed.lastFraction = 1f
                    installs.remove(taskId)
                    DownloadHub.upsert(
                        DownloadHub.HubTask(
                            id = taskId,
                            name = managed.taskName,
                            type = DownloadHub.TaskType.JavaVersion,
                            status = DownloadHub.TaskStatus.Done,
                            step = "全部安装完成",
                            fraction = 1f,
                            targetVersionId = req.version.id,
                        )
                    )
                } catch (e: CancellationException) {
                    optifineMonitor.cancel()
                    if (!managed.pausedFlag.get() && !managed.cancelledFlag.get()) {
                        installs.remove(taskId)
                    }
                } catch (e: Exception) {
                    optifineMonitor.cancel()
                    installs.remove(taskId)
                    DownloadHub.upsert(
                        DownloadHub.HubTask(
                            id = taskId,
                            name = managed.taskName,
                            type = DownloadHub.TaskType.JavaVersion,
                            status = DownloadHub.TaskStatus.Error,
                            step = "原版已装，OptiFine 失败: ${e.message}",
                            error = e.message ?: "",
                            targetVersionId = req.version.id,
                        )
                    )
                } finally {
                    LoaderInstaller.endOrchestratedSession()
                }
                return@launch
            }

            if (req.loaderType == null) {
                managed.lastFraction = 1f
                installs.remove(taskId)
                DownloadHub.upsert(
                    DownloadHub.HubTask(
                        id = taskId,
                        name = managed.taskName,
                        type = DownloadHub.TaskType.JavaVersion,
                        status = DownloadHub.TaskStatus.Done,
                        step = "安装完成",
                        fraction = 1f,
                        targetVersionId = req.version.id,
                    )
                )
                return@launch
            }

            reportProgress("原版完成，正在安装 ${req.loaderType}…", 0.68f)

            val resolvedJavaPath = if (req.loaderType == "Forge" || req.loaderType == "NeoForge") {
                try {
                    JavaManager.resolveJavaForLaunch(req.version.id, req.javaPath) { msg ->
                        reportProgress("准备 Java: $msg", 0.69f)
                    }
                } catch (e: Exception) {
                    installs.remove(taskId)
                    DownloadHub.upsert(
                        DownloadHub.HubTask(
                            id = taskId,
                            name = managed.taskName,
                            type = DownloadHub.TaskType.JavaVersion,
                            status = DownloadHub.TaskStatus.Error,
                            step = "安装 ${req.loaderType} 前 Java 准备失败: ${e.message}",
                            error = e.message ?: "",
                            targetVersionId = req.version.id,
                        )
                    )
                    return@launch
                }
            } else {
                req.javaPath
            }

            val hasOptiFineAfterLoader = req.optifineVersion != null
            val loaderStartFrac = 0.70f
            val loaderEndFrac = if (hasOptiFineAfterLoader) 0.88f else 0.98f

            LoaderInstaller.resetProgress()
            val loaderMonitorJob = launch {
                LoaderInstaller.progress.collect { lp ->
                    if (lp.isRunning && lp.loaderName == req.loaderType) {
                        val mapped = (loaderStartFrac + lp.fraction.coerceIn(0f, 1f) * (loaderEndFrac - loaderStartFrac))
                            .coerceIn(loaderStartFrac, loaderEndFrac)
                        reportProgress("${req.loaderType}: ${lp.step}", mapped)
                    } else if (lp.isRunning && lp.loaderName == "OptiFine" && hasOptiFineAfterLoader) {
                        val mapped = (0.88f + lp.fraction.coerceIn(0f, 1f) * 0.10f).coerceIn(0.88f, 0.98f)
                        reportProgress("OptiFine: ${lp.step}", mapped)
                    }
                }
            }

            LoaderInstaller.beginOrchestratedSession()
            try {
                when (req.loaderType) {
                    "Fabric" -> LoaderInstaller.installFabric(
                        mcVersion = req.version.id,
                        loaderVersion = req.loaderVersion!!,
                        minecraftDir = req.minecraftDir,
                        maxThreads = req.maxThreads,
                    )
                    "Forge" -> LoaderInstaller.installForge(
                        mcVersion = req.version.id,
                        loaderVersion = req.loaderVersion!!,
                        forgeBuild = req.forgeBuild,
                        minecraftDir = req.minecraftDir,
                        baseVersionId = req.customName,
                        javaPath = resolvedJavaPath,
                    )
                    "NeoForge" -> LoaderInstaller.installNeoForge(
                        mcVersion = req.version.id,
                        loaderVersion = req.loaderVersion!!,
                        minecraftDir = req.minecraftDir,
                        baseVersionId = req.customName,
                        javaPath = resolvedJavaPath,
                    )
                }
                if (req.optifineVersion != null) {
                    reportProgress("${req.loaderType} 完成，正在安装 OptiFine…", 0.88f)
                    val resolvedJava = withContext(Dispatchers.IO) {
                        JavaManager.resolveJavaForLaunch(req.version.id, req.javaPath) { }
                    }
                    LoaderInstaller.installOptiFine(
                        mcVersion = req.version.id,
                        optifineVersion = req.optifineVersion,
                        minecraftDir = req.minecraftDir,
                        baseVersionId = req.customName,
                        javaPath = resolvedJava,
                    )
                }
                loaderMonitorJob.cancel()
                managed.lastFraction = 1f
                installs.remove(taskId)
                DownloadHub.upsert(
                    DownloadHub.HubTask(
                        id = taskId,
                        name = managed.taskName,
                        type = DownloadHub.TaskType.JavaVersion,
                        status = DownloadHub.TaskStatus.Done,
                        step = "全部安装完成",
                        fraction = 1f,
                        targetVersionId = req.version.id,
                    )
                )
            } catch (e: CancellationException) {
                loaderMonitorJob.cancel()
                if (!managed.pausedFlag.get() && !managed.cancelledFlag.get()) {
                    installs.remove(taskId)
                }
            } catch (e: Exception) {
                loaderMonitorJob.cancel()
                installs.remove(taskId)
                DownloadHub.upsert(
                    DownloadHub.HubTask(
                        id = taskId,
                        name = managed.taskName,
                        type = DownloadHub.TaskType.JavaVersion,
                        status = DownloadHub.TaskStatus.Error,
                        step = "原版已装，${req.loaderType} 失败: ${e.message}",
                        error = e.message ?: "",
                        targetVersionId = req.version.id,
                    )
                )
            } finally {
                LoaderInstaller.endOrchestratedSession()
            }
        }
        managed.job = job
    }
}
