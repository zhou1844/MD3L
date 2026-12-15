package launcher.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * 启动**准备阶段**状态机 —— 管理准备阶段的平滑递增百分比（0% → 100%）。
 *
 * 游戏进程运行期间的全局锁定由 [GameProcessManager] 统一管理。
 */
object LaunchState {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _isLaunching = MutableStateFlow(false)
    val isLaunching = _isLaunching.asStateFlow()

    private val _statusMessage = MutableStateFlow("")
    val statusMessage = _statusMessage.asStateFlow()

    private val _progress = MutableStateFlow(0)
    val progress = _progress.asStateFlow()

    @Volatile
    private var targetProgress = 0
    @Volatile
    private var stageCeiling = 22
    private var tickerJob: Job? = null

    fun begin(msg: String = "正在启动…") {
        _isLaunching.value = true
        _statusMessage.value = msg
        _progress.value = 3
        targetProgress = 5
        stageCeiling = 24
        startSmoothTicker()
    }

    fun updateMessage(msg: String) {
        _statusMessage.value = msg
    }

    fun updateProgress(value: Int, msg: String? = null) {
        val clamped = value.coerceIn(0, 100)
        if (clamped > targetProgress) {
            targetProgress = clamped
        }
        stageCeiling = when {
            clamped >= 96 -> 99
            clamped >= 80 -> 95
            clamped >= 55 -> 84
            clamped >= 35 -> 58
            clamped >= 20 -> 38
            else -> 24
        }
        if (_progress.value < clamped && clamped - _progress.value >= 12) {
            _progress.value = clamped
        }
        if (msg != null) _statusMessage.value = msg
    }

    private fun startSmoothTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive && _isLaunching.value) {
                delay(110)
                val cur = _progress.value
                val target = maxOf(targetProgress, stageCeiling)
                if (cur < target) {
                    val step = when {
                        targetProgress - cur >= 8 -> 2
                        else -> 1
                    }
                    _progress.value = (cur + step).coerceAtMost(99)
                }
            }
        }
    }

    fun end() {
        tickerJob?.cancel()
        tickerJob = null
        _isLaunching.value = false
        _statusMessage.value = ""
        _progress.value = 0
        targetProgress = 0
        stageCeiling = 24
    }

    fun attachProcess(
        process: Process,
        versionId: String = "",
        logFile: File? = null,
        edition: GameEdition = GameEdition.Java,
        onExit: (() -> Unit)? = null,
    ) {
        tickerJob?.cancel()
        tickerJob = null
        _progress.value = 100
        _isLaunching.value = false
        _statusMessage.value = ""
        _progress.value = 0
        targetProgress = 0
        GameProcessManager.attachProcess(process, versionId, logFile, edition, onExit)
    }

    fun forceKill() {
        GameProcessManager.forceKill()
        end()
    }
}
