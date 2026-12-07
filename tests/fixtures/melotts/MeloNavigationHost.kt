package org.llmasr.minimal

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler

/** Calls the actual Activity and Kotlin route adapter on the shared host platform. */
object MeloNavigationHost {
    @JvmStatic fun picker() {
        NavigationContractTest.Fixture().use { f ->
            val a = f.main(null)
            NavigationContractTest.click(a, "转写")
            NavigationContractTest.click(a, "安装 MeloTTS 模型")
            val first = a.request
            a.onPause()
            a.onActivityResult(first, Activity.RESULT_OK, NavigationContractTest.target())
            check(MeloGraphHost.melo(f.g).installs == 0, "paused picker return is deferred")
            a.onResume()
            check(MeloGraphHost.melo(f.g).installs == 1 && MeloGraphHost.melo(f.g).installVisible!!.asBoolean, "resume consumes current Melo ticket exactly once")
            a.onActivityResult(first, Activity.RESULT_OK, NavigationContractTest.target())
            check(MeloGraphHost.melo(f.g).installs == 1, "late duplicate Melo result ignored")
            val stale = MeloGraphHost.melo(f.g).installVisible!!
            NavigationContractTest.click(a, "安装 MeloTTS 模型")
            val second = a.request
            NavigationContractTest.click(a, "返回首页")
            check(!stale.asBoolean, "leaving the page revokes original import capability")
            a.onActivityResult(second, Activity.RESULT_OK, NavigationContractTest.target())
            NavigationContractTest.click(a, "转写")
            check(!stale.asBoolean && MeloGraphHost.melo(f.g).installs == 1, "fresh TRANSCRIBE does not revive revoked URI")
            NavigationContractTest.click(a, "安装 MeloTTS 模型")
            val third = a.request
            val saved = Bundle()
            a.onSaveInstanceState(saved)
            a.onPause()
            a.onDestroy()
            val b = f.main(saved)
            b.onActivityResult(third, Activity.RESULT_OK, NavigationContractTest.target())
            check(MeloGraphHost.melo(f.g).installs == 1, "recreated activity rejects stale picker result")
            NavigationContractTest.click(b, "安装 MeloTTS 模型")
            val fourth = b.request
            check(fourth > third, "picker requests never reused")
            b.onNewIntent(Intent(MainActivity.ACTION_IME_SETTINGS))
            b.onActivityResult(fourth, Activity.RESULT_OK, NavigationContractTest.target())
            check(MeloGraphHost.melo(f.g).installs == 1, "new intent revokes picker immediately")
            b.onPause()
            b.onDestroy()
        }
    }

    @JvmStatic fun refresh() {
        NavigationContractTest.Fixture().use { f ->
            val a = f.main(null)
            NavigationContractTest.click(a, "转写")
            Handler.drain()
            f.g.state.setLastText("只朗读测试文字")
            MeloGraphHost.melo(f.g).busy = true
            MeloGraphHost.melo(f.g).afterStatusRead = Runnable {
                val completion = Thread {
                    MeloGraphHost.melo(f.g).present = true
                    MeloGraphHost.melo(f.g).busy = false
                    f.g.state.notifyChange()
                }
                completion.start()
                completion.join(3000)
                check(!completion.isAlive, "completion must post during render")
            }
            Handler.tick()
            check(NavigationContractTest.visibleText(a.content).contains("正在安装测试模型") &&
                !NavigationContractTest.find(a.content, "朗读结果").isEnabled, "first render consumed pre-terminal snapshot")
            check(Handler.pending.size == 1, "export poll must not erase import terminal notification")
            Handler.tick()
            check(NavigationContractTest.visibleText(a.content).contains("MeloTTS 模型已安装。") &&
                NavigationContractTest.find(a.content, "朗读结果").isEnabled &&
                !NavigationContractTest.find(a.content, "安装 MeloTTS 模型").isEnabled,
                "terminal notification alone refreshes model actions")
            a.onPause()
            a.onDestroy()
        }
    }
    private fun check(ok: Boolean, message: String) { if (!ok) throw AssertionError(message) }
}
