package org.llmasr.minimal

import android.app.Activity
import android.os.Bundle
import android.os.Handler

/** Actual shared model Activity retains the original picker admission/revocation assertions. */
object MeloNavigationHost {
    internal fun models(f: NavigationContractTest.Fixture): ModelManagementActivity = ModelManagementActivity().also {
        it.onCreate(null); it.onResume(); Handler.drain(); f.drain(); Handler.drain()
    }
    @JvmStatic fun picker() {
        NavigationContractTest.Fixture().use { f ->
            val a = models(f)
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
            a.onBackPressed()
            check(!stale.asBoolean, "leaving the page revokes original import capability")
            a.onActivityResult(second, Activity.RESULT_OK, NavigationContractTest.target())
            check(MeloGraphHost.melo(f.g).installs == 1, "finished model page cannot revive picker")
            a.onPause(); a.onStop(); a.onDestroy()
            val b = models(f)
            NavigationContractTest.click(b, "安装 MeloTTS 模型")
            val third = b.request
            val saved = Bundle(); b.onSaveInstanceState(saved)
            b.onPause(); b.onDestroy()
            val c = ModelManagementActivity(); c.onCreate(saved); c.onResume(); Handler.drain(); f.drain(); Handler.drain()
            c.onActivityResult(third, Activity.RESULT_OK, NavigationContractTest.target())
            check(MeloGraphHost.melo(f.g).installs == 1, "recreated activity rejects stale picker result")
            NavigationContractTest.click(c, "安装 MeloTTS 模型")
            val fourth = c.request
            check(fourth > third, "picker requests never reused")
            c.onPause(); c.onStop(); c.onDestroy()
            c.onActivityResult(fourth, Activity.RESULT_OK, NavigationContractTest.target())
            check(MeloGraphHost.melo(f.g).installs == 1, "destroyed model page ignores late provider result")
        }
    }
    @JvmStatic fun refresh() {
        NavigationContractTest.Fixture().use { f ->
            val a = models(f)
            MeloGraphHost.melo(f.g).busy = true
            MeloGraphHost.melo(f.g).afterStatusRead = Runnable {
                val completion = Thread {
                    MeloGraphHost.melo(f.g).present = true
                    MeloGraphHost.melo(f.g).busy = false
                    MeloGraphHost.melo(f.g).changed()
                }
                completion.start(); completion.join(3000)
                check(!completion.isAlive, "completion must post during render")
            }
            val render = ModelManagementActivity::class.java.getDeclaredMethod("render"); render.isAccessible = true; render.invoke(a)
            check(NavigationContractTest.visibleText(a.content).contains("正在安装测试模型"), "first render consumed pre-terminal snapshot")
            check(Handler.pending.size == 1, "terminal notification alone refreshes model actions")
            Handler.tick()
            check(NavigationContractTest.visibleText(a.content).contains("MeloTTS 模型已安装。") &&
                !NavigationContractTest.find(a.content, "安装 MeloTTS 模型").isEnabled,
                "terminal notification alone refreshes model actions")
            a.onPause(); a.onStop(); a.onDestroy()
        }
    }
    private fun check(ok: Boolean, message: String) { if (!ok) throw AssertionError(message) }
}
