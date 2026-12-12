package org.llmasr.minimal

import android.os.Bundle
import android.os.Handler
import android.widget.EditText

/** MainActivity is real Kotlin; platform/Compose projection is only a host fake. */
object ReadAloudNavigationHost {
    @JvmStatic fun main(args: Array<String>) {
        NavigationContractTest.Fixture().use { f ->
            val a = f.main(null)
            f.g.state.setLastText("合成的 ASR 隔离标记")
            NavigationContractTest.click(a, "朗读"); Handler.drain()
            check(NavigationContractTest.page(a) == "READ_ALOUD", "independent read-aloud HOME entry without ASR")
            check(f.g.asr.record == 0 && !f.owner.isBusy() && MeloGraphHost.melo(f.g).installs == 0,
                "visiting read-aloud starts no ASR recording model or service task")
            val ui = field(a)
            check(ui.text.toString().isEmpty(), "ASR result must never prefill read-aloud")
            ui.setText("合成的手动朗读文字")
            f.g.state.notifyChange(); Handler.tick()
            check(field(a) === ui && ui.text.toString() == "合成的手动朗读文字", "repaint preserves same non-persistent editor")
            val saved = Bundle(); a.onSaveInstanceState(saved)
            check(saved.values.keys == setOf("page", "language", "waveHighWater"), "no speech text engine or capability in Bundle")
            NavigationContractTest.click(a, "共用设置 · ASR / TTS"); Handler.drain()
            check(NavigationContractTest.visibleText(a.content).contains("ASR · 转写设置") &&
                NavigationContractTest.visibleText(a.content).contains("TTS · 朗读设置"), "settings are one shared page")
            a.onBackPressed(); NavigationContractTest.click(a, "朗读"); Handler.drain()
            NavigationContractTest.click(a, "共用模型管理 · ASR / TTS")
            check(a.starts.last().target == ModelManagementActivity::class.java, "read-aloud uses original shared model Activity")
            a.onPause(); a.onDestroy()
            val b = f.main(saved); Handler.drain()
            check(NavigationContractTest.page(b) == "READ_ALOUD" && field(b).text.toString().isEmpty(), "restore logical route but never private draft")
            b.onBackPressed(); NavigationContractTest.click(b, "转写"); Handler.drain()
            check(NavigationContractTest.find(b.content, "朗读结果") == null && NavigationContractTest.find(b.content, "安装 MeloTTS 模型") == null,
                "transcription page has no implicit TTS controls")
            b.onPause(); b.onDestroy()
        }
        println("PASS independent read-aloud current MainActivity navigation and ephemeral draft")
    }
    private fun field(a: MainActivity): EditText {
        val owner = MainActivity::class.java.getDeclaredField("readAloudUi").apply { isAccessible = true }.get(a)
        return ReadAloudUi::class.java.getDeclaredField("field").apply { isAccessible = true }.get(owner) as EditText
    }
    private fun check(ok: Boolean, message: String) { if (!ok) throw AssertionError(message) }
}
