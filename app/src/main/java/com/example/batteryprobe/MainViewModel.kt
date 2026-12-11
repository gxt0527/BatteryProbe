package com.example.batteryprobe

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.batteryprobe.data.BaaUnlocker
import com.example.batteryprobe.data.BatteryRepository
import com.example.batteryprobe.model.BatterySnapshot
import com.example.batteryprobe.model.UnlockOutcome
import com.example.batteryprobe.model.UnlockState
import com.example.batteryprobe.root.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val _snapshot = MutableStateFlow(BatterySnapshot())
    val snapshot: StateFlow<BatterySnapshot> = _snapshot.asStateFlow()

    private val _unlock = MutableStateFlow(UnlockState())
    val unlock: StateFlow<UnlockState> = _unlock.asStateFlow()

    private val _rootReady = MutableStateFlow(false)
    val rootReady: StateFlow<Boolean> = _rootReady.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** 最近一次开关操作结果，用于卡片上显示成功/失败横幅 */
    private val _lastOutcome = MutableStateFlow<UnlockOutcome?>(null)
    val lastOutcome: StateFlow<UnlockOutcome?> = _lastOutcome.asStateFlow()

    private val _log = MutableStateFlow("")
    val log: StateFlow<String> = _log.asStateFlow()

    /** 日志写入锁：su 回调线程与协程都会写，不加锁会交错出乱码 */
    private val logLock = Any()

    init {
        // 进页面先读一次广播数据（不需要 root），再尝试拿 root 并读完整状态。
        // su 首次会弹 KernelSU 授权框，放在 IO 线程避免卡 UI。
        refreshSnapshot()
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { RootShell.detect() }
            _rootReady.value = ok
            if (ok) {
                appendLog("Root 已就绪：${withContext(Dispatchers.IO) { RootShell.identity() }}")
                // 首次 readSnapshot 发生在 root 就绪之前，只能读广播；
                // root 到手后必须再读一次，否则容量/循环那些 sysfs 字段会一直显示 —
                refreshSnapshot()
                refreshUnlock()
            } else {
                appendLog("未获取 Root —— 点「获取 Root」授权后可解除锁容（读数不受影响）")
            }
        }
    }

    fun appendLog(text: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        synchronized(logLock) {
            val merged = buildString {
                append(_log.value)
                if (isNotEmpty() && !endsWith("\n")) append('\n')
                append("[$ts] ").append(text).append('\n')
            }
            _log.value = if (merged.length > 24_000) merged.takeLast(24_000) else merged
        }
    }

    fun clearLog() {
        synchronized(logLock) { _log.value = "" }
    }

    fun requestRoot() {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            appendLog("正在请求 Root 授权…（KernelSU 会弹窗）")
            val ok = withContext(Dispatchers.IO) { RootShell.detect() }
            _rootReady.value = ok
            if (ok) {
                appendLog("✓ Root 授权成功：${withContext(Dispatchers.IO) { RootShell.identity() }}")
                refreshSnapshot()
                _unlock.value = withContext(Dispatchers.IO) { BaaUnlocker.state() }
            } else {
                appendLog("✗ 未拿到 Root（未授权或超时）")
            }
            _busy.value = false
        }
    }

    fun refreshSnapshot() {
        viewModelScope.launch {
            _snapshot.value = withContext(Dispatchers.IO) {
                BatteryRepository.readSnapshot(getApplication())
            }
        }
    }

    fun refreshUnlock() {
        viewModelScope.launch {
            _unlock.value = withContext(Dispatchers.IO) { BaaUnlocker.state() }
        }
    }

    /** 刷新按钮：读数 + 开关状态一起刷 */
    fun refreshAll() {
        if (_busy.value) return
        refreshSnapshot()
        viewModelScope.launch {
            _busy.value = true
            _unlock.value = withContext(Dispatchers.IO) { BaaUnlocker.state() }
            _snapshot.value = withContext(Dispatchers.IO) {
                BatteryRepository.readSnapshot(getApplication())
            }
            _busy.value = false
        }
    }

    /**
     * 开关动作。enabled=true 解锁，false 恢复原厂。
     *
     * 全程在 IO 线程：su 调用 + 读配置解密 + 写循环计数 + 等服务重跑，总耗时约 2–4 秒。
     */
    fun setUnlock(enabled: Boolean) {
        if (_busy.value) return
        viewModelScope.launch {
            _busy.value = true
            _lastOutcome.value = null
            appendLog(if (enabled) "===== 开始解除电池锁容 =====" else "===== 开始恢复原厂 =====")

            val outcome = withContext(Dispatchers.IO) {
                if (enabled) BaaUnlocker.enable() else BaaUnlocker.disable()
            }
            _lastOutcome.value = outcome
            appendLog((if (outcome.ok) "✓ " else "✗ ") + outcome.title + "：" + outcome.message)
            if (outcome.detail.isNotBlank()) appendLog(outcome.detail)

            // 解锁后抓一次内核侧证据，证明参数真的下发了（而不是只挂了个文件）
            if (enabled && outcome.ok) {
                val ev = withContext(Dispatchers.IO) { BaaUnlocker.kernelEvidence() }
                if (ev.isNotBlank()) appendLog("内核侧：\n$ev") else appendLog("内核侧暂无日志（可插上充电器后再看）")
            }

            _unlock.value = withContext(Dispatchers.IO) { BaaUnlocker.state() }
            _snapshot.value = withContext(Dispatchers.IO) {
                BatteryRepository.readSnapshot(getApplication())
            }
            _busy.value = false
            appendLog("===== 完成 =====")
        }
    }
}
