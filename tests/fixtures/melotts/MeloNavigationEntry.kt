package org.llmasr.minimal

import android.os.Bundle

/** New coverage is called only by this Kotlin entry; legacy Java caller remains byte-identical. */
object MeloNavigationEntry {
    @JvmStatic fun main(args: Array<String>) {
        val mode = args.firstOrNull() ?: "all"
        when (mode) {
            "melo" -> MeloNavigationHost.picker()
            "melo-picker" -> MeloPickerHost.main(emptyArray())
            "melo-refresh" -> MeloNavigationHost.refresh()
            "entry" -> entry()
            "read-aloud" -> ReadAloudNavigationHost.main(emptyArray())
            "review" -> for (mode in arrayOf("asr-getters", "stale-engine", "switch-back", "reentry", "capture-guard")) ReadAloudReviewHost.main(arrayOf(mode))
            "all" -> {
                NavigationContractTest.tree(); entry(); NavigationContractTest.settingsEntry(); ReadAloudNavigationHost.main(emptyArray())
                NavigationContractTest.capture(); NavigationContractTest.waveAndText(); NavigationContractTest.vadOptIn()
                NavigationContractTest.detailOwner(); NavigationContractTest.lifecycleEntry(); NavigationContractTest.txtLifecycle()
                NavigationContractTest.modelBackMatrix(); NavigationContractTest.staleCaptureDialogs(); NavigationContractTest.platformDismissGap()
                MeloPickerHost.main(emptyArray())
                for (mode in arrayOf("asr-getters", "stale-engine", "switch-back", "reentry")) ReadAloudReviewHost.main(arrayOf(mode))
            }
            else -> NavigationContractTest.main(args)
        }
        println("PASS real Activity navigation $mode")
    }
    private fun check(value: Boolean, message: () -> String) { if (!value) throw AssertionError(message()) }
    @JvmStatic fun checkLegacySavedKeys(saved: Bundle) {
        // The unchanged legacy contract describes its original three values;
        // verify the complete current set first, then project only its view.
        check(saved.values.keys == setOf("page", "language", "waveHighWater")) {
            "saved state must contain only route, language and picker high-water marks"
        }
    }
    private fun entry() {
        NavigationContractTest.Fixture().use { f ->
            val a = f.main(null)
            NavigationContractTest.click(a, "转写")
            a.onPause(); a.onNewIntent(android.content.Intent().putExtra("page", "TRANSCRIBE")); a.onResume()
            check(NavigationContractTest.page(a) == "HOME") { "external app entry must normalize HOME through capture guard" }
            NavigationContractTest.click(a, "转写"); a.onPause(); a.onResume()
            check(NavigationContractTest.page(a) == "TRANSCRIBE") { "ordinary resume preserves page" }
            val saved = Bundle(); a.onSaveInstanceState(saved); checkLegacySavedKeys(saved)
            a.onPause(); a.onDestroy()
            val b = f.main(saved)
            check(NavigationContractTest.page(b) == "TRANSCRIBE") { "valid logical reconstruction" }
            b.onPause(); b.onDestroy(); saved.putString("page", "arbitrary")
            val c = f.main(saved)
            check(NavigationContractTest.page(c) == "HOME") { "illegal page fails HOME" }
            c.onPause(); c.onDestroy()
        }
    }
}
