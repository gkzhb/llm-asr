package org.llmasr.minimal

import android.os.Handler
import org.llmasr.minimal.transcription.AppState
import org.llmasr.minimal.model.ModelReadiness
import org.llmasr.minimal.model.ModelAccess
import org.llmasr.minimal.modelmanagement.ModelManagementController

/** Calls real Main/Screen action objects; no generated Java implementation. */
object ReadAloudReviewHost {
    private class GuardGraph(f: NavigationContractTest.Fixture) : AppGraph(f.g.controller, f.g.repository, f.g.ready, f.owner) {
        var denied = false
        var reads = 0
        private fun checkRead() { reads++; if (denied) throw AssertionError("READ_ALOUD must not read ASR getters") }
        override fun appState(): AppState { checkRead(); return super.appState() }
        override fun readiness(): ModelReadiness { checkRead(); return super.readiness() }
        override fun modelAccess(): ModelAccess { checkRead(); return super.modelAccess() }
        override fun modelManagement(): ModelManagementController { checkRead(); return super.modelManagement() }
        override fun asrOperation(): AppGraph.Asr { checkRead(); return super.asrOperation() }
    }
    @JvmStatic fun main(args: Array<String>) {
        when (args.single()) {
            "asr-getters" -> NavigationContractTest.Fixture().use { f ->
                val a = f.main(null)
                NavigationContractTest.click(a, "朗读"); Handler.drain()
                val guard = GuardGraph(f)
                MainActivity::class.java.getDeclaredField("graph").apply { isAccessible = true }.set(a, guard)
                guard.denied = true
                try {
                    MainActivity::class.java.getDeclaredMethod("refresh").apply { isAccessible = true }.invoke(a)
                    check(guard.reads == 0, "READ_ALOUD must not read ASR getters")
                } catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
                finally { guard.denied = false; guard.worker.close(); a.onPause(); a.onDestroy() }
            }
            "stale-engine", "switch-back", "reentry" -> NavigationContractTest.Fixture().use { f ->
                val a = f.main(null); NavigationContractTest.click(a, "朗读"); Handler.drain()
                val owner = MainActivity::class.java.getDeclaredField("readAloudUi").apply { isAccessible = true }.get(a)
                val field = ReadAloudUi::class.java.getDeclaredField("field").apply { isAccessible = true }.get(owner) as android.widget.EditText
                field.setText("固定合成手输")
                val oldStart = NavigationContractTest.find(a.content, "开始朗读")
                val beforeInit = org.llmasr.minimal.tts.AndroidSpeechClient.creations
                if (args.single() == "reentry") { a.onPause(); a.onResume() }
                else NavigationContractTest.click(a, "Android 系统 TTS · 第三方引擎")
                if (args.single() == "switch-back") {
                    Handler.drain(); NavigationContractTest.click(a, "MeloTTS · 离线")
                }
                oldStart.performClick()
                try { check(!f.owner.isBusy(), "stale rendered engine action must never submit") }
                finally { f.drain(); a.onPause(); a.onDestroy() }
                check(org.llmasr.minimal.tts.AndroidSpeechClient.creations == beforeInit, "stale rendered action must never initialize platform TTS")
            }
            "capture-guard" -> { NavigationContractTest.capture(); NavigationContractTest.staleCaptureDialogs() }
            else -> throw AssertionError("unknown review host mode")
        }
        println("PASS actual Main review contract ${args.single()}")
    }
    private fun check(value: Boolean, message: String) { if (!value) throw AssertionError(message) }
}
