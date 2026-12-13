package org.llmasr.minimal.tts

import android.content.Context
import android.net.Uri
import org.llmasr.minimal.task.TaskCoordinator
import java.util.function.BooleanSupplier

/** Navigation-only assembly fake. Real import/request/platform contracts are tested separately. */
@Suppress("UNUSED_PARAMETER")
class MeloApp(app: Context?, tasks: TaskCoordinator?, release: ReleaseAsr?, changed: Runnable?) {
    fun interface ReleaseAsr { fun release() }
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Runnable>()
    fun addListener(listener: Runnable) { listeners.addIfAbsent(listener) }
    fun removeListener(listener: Runnable) { listeners.remove(listener) }
    fun changed() { listeners.forEach { it.run() } }
    @JvmField var installs = 0
    @JvmField var cancels = 0
    @JvmField var stops = 0
    @JvmField var installVisible: BooleanSupplier? = null
    @JvmField var busy = false
    @JvmField var present = false
    @JvmField var afterStatusRead: Runnable? = null
    fun install(uri: Uri?, visible: BooleanSupplier): Boolean {
        if (!visible.asBoolean) throw AssertionError("picker admission must be visible")
        installs++
        installVisible = visible
        return true
    }
    fun readableHere() = true
    fun importing() = busy
    fun modelPresent() = present
    fun modelFiles() = "固定模型合成测试清单"
    fun requestedAsrRelease() = false
    private var pause = 100
    fun pauseMilliseconds() = pause
    var pauseSaveAllowed = true
    fun setPauseMilliseconds(value: Int): Boolean { if (!pauseSaveAllowed) return false; pause = value; return true }
    fun resetPause(): Boolean { if (!pauseSaveAllowed) return false; pause = 100; return true }
    fun modelStatus(): String {
        val snapshot = if (present) "MeloTTS 模型已安装。" else if (busy) "正在安装测试模型…" else ""
        val hook = afterStatusRead
        afterStatusRead = null
        hook?.run()
        return snapshot
    }
    fun start(text: String?, visible: BooleanSupplier): Boolean = throw AssertionError("unexpected synth")
    fun state() = MeloReadAloud.State.IDLE
    fun stop() { stops++ }
    fun cancelImport() { cancels++ }
}
