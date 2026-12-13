package org.llmasr.minimal.tts

import android.app.KeyguardManager
import android.content.ContentResolver
import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.PowerManager
import org.llmasr.minimal.task.TaskCoordinator
import java.util.concurrent.Executors
import java.util.function.BooleanSupplier

/** Application-scoped assembly. No Activity or provider grant is retained here. */
class MeloApp(app: Context, coordinator: TaskCoordinator, releaseAsr: ReleaseAsr, changed: Runnable) {
    fun interface ReleaseAsr {
        @Throws(Exception::class)
        fun release()
    }
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Runnable>()
    private val notify = Runnable {
        changed.run()
        for (listener in listeners) try { listener.run() } catch (_: RuntimeException) { /* UI observation only. */ }
    }
    fun addListener(listener: Runnable) { listeners.addIfAbsent(listener) }
    fun removeListener(listener: Runnable) { listeners.remove(listener) }
    fun modelFiles(): String = MeloModelStore.expectedFiles()
    private val resolver = app.contentResolver
    private val keyguard = app.getSystemService(KeyguardManager::class.java)
    private val power = app.getSystemService(PowerManager::class.java)
    private val runtime = MeloRuntime.get(app).also { it.bindRelease(releaseAsr) }
    private val store = runtime.store
    fun pauseMilliseconds(): Int = runtime.pauses.milliseconds()
    fun setPauseMilliseconds(value: Int): Boolean = runtime.pauses.set(value)
    fun resetPause(): Boolean = runtime.pauses.reset()
    private val modelImport = MeloImport(store,
        Executors.newSingleThreadExecutor { Thread(it, "melo-import-worker") }, notify)
    private val player = MeloPlayback(app.getSystemService(AudioManager::class.java))
    private val readAloud = MeloReadAloud(coordinator, runtime::generate, player::play, notify)

    fun state(): MeloReadAloud.State = readAloud.state()
    fun modelStatus(): String = modelImport.message()
    fun modelPresent(): Boolean = modelImport.present()
    fun importing(): Boolean = modelImport.busy()
    fun requestedAsrRelease(): Boolean = runtime.requestedAsrRelease
    fun cancelImport() = modelImport.cancel()
    fun readableHere(): Boolean = power != null && power.isInteractive && keyguard != null && !keyguard.isKeyguardLocked
    fun stop() = readAloud.stop()
    fun start(text: String?, visible: BooleanSupplier): Boolean =
        modelPresent() && readAloud.start(text) { visible.asBoolean && readableHere() }

    fun install(uri: Uri?, visible: BooleanSupplier): Boolean {
        if (uri == null || ContentResolver.SCHEME_CONTENT != uri.scheme) return false
        return modelImport.install({ resolver.openInputStream(uri) }, visible, ::readableHere)
    }

}
