package org.llmasr.minimal.tts

import android.content.Context
import org.llmasr.minimal.task.TaskCoordinator

/** ASR host assembly only: preserve one coordinator without running TTS or platform storage. */
class MeloRuntime private constructor() {
    val tasks = TaskCoordinator()
    fun bindRelease(release: MeloApp.ReleaseAsr) {}
    companion object {
        private val instances = java.util.IdentityHashMap<Context, MeloRuntime>()
        fun get(context: Context): MeloRuntime = synchronized(instances) {
            instances[context] ?: MeloRuntime().also { instances[context] = it }
        }
    }
}
