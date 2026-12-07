package org.llmasr.minimal.tts

import android.content.Context
import org.llmasr.minimal.task.TaskCoordinator

/** Deliberately unavailable TTS in the actual ASR/IME host fixture. */
@Suppress("UNUSED_PARAMETER")
class MeloApp(c: Context, t: TaskCoordinator, r: ReleaseAsr, changed: Runnable) {
    fun interface ReleaseAsr { fun release() }
    init { throw AssertionError("Unexpected TTS use in ASR host") }
}
