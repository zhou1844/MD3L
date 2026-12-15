package launcher.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * 统一下载/安装任务中心。
 *
 * 把 Java 版本下载、Bedrock 下载、资源下载、加载器安装等事件汇总到一个列表，
 * 供全局悬浮球和下载管理页面使用；保证被关闭/取消的任务不会因异步回调重新弹出。
 */
object DownloadHub {

    enum class TaskType { JavaVersion, BedrockVersion, LoaderInstall, ResourceDownload }
    enum class TaskStatus { Running, Paused, Done, Error }

    data class HubTask(
        val id: String,
        val name: String,
        val type: TaskType,
        val status: TaskStatus = TaskStatus.Running,
        val step: String = "",
        val fraction: Float = 0f,
        val error: String = "",
        val targetVersionId: String = "",
    )

    private val _tasks = MutableStateFlow<List<HubTask>>(emptyList())
    val tasks: StateFlow<List<HubTask>> = _tasks.asStateFlow()

    private val pauseActions = ConcurrentHashMap<String, () -> Unit>()
    private val resumeActions = ConcurrentHashMap<String, () -> Unit>()
    private val closeActions = ConcurrentHashMap<String, () -> Unit>()
    private val hiddenTasks = ConcurrentHashMap.newKeySet<String>()
    private val cancelledTasks = ConcurrentHashMap.newKeySet<String>()
    private val pausedTasks = ConcurrentHashMap.newKeySet<String>()

    val activeCount: Int
        get() = _tasks.value.count { it.status == TaskStatus.Running }

    val overallFraction: Float
        get() {
            val running = _tasks.value.filter { it.status == TaskStatus.Running }
            return if (running.isEmpty()) 0f
            else running.map { it.fraction }.average().toFloat()
        }

    fun isCancelled(id: String): Boolean = id in cancelledTasks

    fun isPaused(id: String): Boolean = id in pausedTasks

    fun hasPauseResume(id: String): Boolean = pauseActions.containsKey(id) || resumeActions.containsKey(id)

    /**
     * 显式开始或恢复一个任务前清除取消/隐藏标记，确保仅由用户显式触发时才可恢复。
     */
    fun prepareTask(id: String) {
        cancelledTasks.remove(id)
        hiddenTasks.remove(id)
        pausedTasks.remove(id)
    }

    fun upsert(task: HubTask) {
        if (task.id in cancelledTasks || task.id in hiddenTasks) {
            return
        }
        if (task.id in pausedTasks && task.status == TaskStatus.Running) {
            return
        }
        val cur = _tasks.value.toMutableList()
        val idx = cur.indexOfFirst { it.id == task.id }
        if (idx >= 0) cur[idx] = task else cur.add(0, task)
        _tasks.value = cur
        if (task.status == TaskStatus.Done || task.status == TaskStatus.Error) {
            pausedTasks.remove(task.id)
            pauseActions.remove(task.id)
            resumeActions.remove(task.id)
        }
    }

    fun remove(id: String) {
        hiddenTasks.add(id)
        cancelledTasks.add(id)
        pausedTasks.remove(id)
        _tasks.value = _tasks.value.filter { it.id != id }
        pauseActions.remove(id)
        resumeActions.remove(id)
        closeActions.remove(id)
    }

    fun registerControls(id: String, onPause: (() -> Unit)? = null, onResume: (() -> Unit)? = null, onClose: (() -> Unit)? = null) {
        if (id in cancelledTasks) return
        if (onPause != null) pauseActions[id] = onPause
        if (onResume != null) resumeActions[id] = onResume
        if (onClose != null) closeActions[id] = onClose
    }

    fun pause(id: String) {
        pausedTasks.add(id)
        pauseActions[id]?.invoke()
    }

    fun resume(id: String) {
        if (id in cancelledTasks) return
        pausedTasks.remove(id)
        resumeActions[id]?.invoke()
    }

    fun close(id: String) {
        cancelledTasks.add(id)
        hiddenTasks.add(id)
        pausedTasks.remove(id)
        _tasks.value = _tasks.value.filter { it.id != id }
        val action = closeActions.remove(id)
        pauseActions.remove(id)
        resumeActions.remove(id)
        action?.invoke()
    }

    fun clearFinished() {
        _tasks.value = _tasks.value.filter { it.status == TaskStatus.Running || it.status == TaskStatus.Paused }
    }
}
