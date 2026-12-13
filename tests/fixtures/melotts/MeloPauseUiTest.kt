package org.llmasr.minimal

import android.os.Handler

/** Actual settings UI callbacks; storage implementation is verified separately. */
object MeloPauseUiTest {
    @JvmStatic fun main(args: Array<String>) {
        NavigationContractTest.Fixture().use { f ->
            val activity = f.main(null)
            try {
                NavigationContractTest.click(activity, "朗读"); Handler.drain()
                NavigationContractTest.click(activity, "共用设置 · ASR / TTS"); Handler.drain()
                check(NavigationContractTest.visibleText(activity.content).contains("MeloTTS 基准停顿：100 ms"))
                NavigationContractTest.click(activity, "25 ms"); Handler.drain()
                check(MeloGraphHost.melo(f.g).pauseMilliseconds() == 25)
                val text = NavigationContractTest.visibleText(activity.content)
                check(text.contains("MeloTTS 基准停顿：25 ms") && text.contains("37.5 ms") && text.contains("62.5 ms") && text.contains("100 ms"))
                NavigationContractTest.click(activity, "恢复 Melo 停顿默认值（100 ms）"); Handler.drain()
                check(MeloGraphHost.melo(f.g).pauseMilliseconds() == 100)
                NavigationContractTest.click(activity, "0 ms"); Handler.drain()
                check(MeloGraphHost.melo(f.g).pauseMilliseconds() == 0)
                MeloGraphHost.melo(f.g).pauseSaveAllowed = false
                NavigationContractTest.click(activity, "25 ms"); Handler.drain()
                check(NavigationContractTest.visibleText(activity.content).contains("停顿设置未保存，请重试。"))
                check(MeloGraphHost.melo(f.g).pauseMilliseconds() == 0)
            } finally { activity.onPause(); activity.onDestroy(); f.drain() }
        }
        println("PASS actual TTS settings pause choices/effective duration/reset/zero")
    }
}
