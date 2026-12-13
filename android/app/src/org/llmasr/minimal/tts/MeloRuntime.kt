package org.llmasr.minimal.tts

import android.content.Context
import org.llmasr.minimal.task.TaskCoordinator
import java.util.concurrent.CancellationException
import java.util.function.BooleanSupplier

/** Lightweight process scope. Starting the engine does not install AppGraph or ASR/log/history. */
class MeloRuntime private constructor(app: Context) {
    val tasks = TaskCoordinator()
    val store = MeloModelStore(app.noBackupFilesDir.toPath())
    val pauses = MeloPauseSettings(object : MeloPauseSettings.Store {
        private val preferences = app.getSharedPreferences("melo-tts", Context.MODE_PRIVATE)
        override fun read(): Int? = if (preferences.contains("pause-ms")) preferences.getInt("pause-ms", MeloPauseSettings.DEFAULT) else null
        override fun commit(milliseconds: Int): Boolean = preferences.edit().putInt("pause-ms", milliseconds).commit()
    })
    @Volatile private var releaseAsr: MeloApp.ReleaseAsr = MeloApp.ReleaseAsr {}
    @Volatile var requestedAsrRelease = false
        private set
    fun bindRelease(release: MeloApp.ReleaseAsr) { releaseAsr = release }
    fun present(): Boolean = try { store.present() } catch (_: Exception) { false }

    /** Must run under tasks ownership on its worker. Verify/load once per whole utterance. */
    fun generate(text: ByteArray, cancelled: BooleanSupplier): ShortArray = generate(text, false, cancelled)
    fun generateProvider(text: ByteArray, cancelled: BooleanSupplier): ShortArray = generate(text, true, cancelled)
    private fun generate(text: ByteArray, provider: Boolean, cancelled: BooleanSupplier): ShortArray {
        val pause = pauses.milliseconds()
        val check = MeloModelStore.Check { if (cancelled.asBoolean) throw CancellationException() }
        val root = store.verify(check)
        check.run()
        releaseAsr.release()
        requestedAsrRelease = true
        check.run()
        return JniMeloSynthesis.generate(root, text, pause, provider, cancelled)
    }
    companion object {
        @Volatile private var instance: MeloRuntime? = null
        fun get(context: Context): MeloRuntime = instance ?: synchronized(this) {
            instance ?: MeloRuntime(context.applicationContext).also { instance = it }
        }
    }
}
