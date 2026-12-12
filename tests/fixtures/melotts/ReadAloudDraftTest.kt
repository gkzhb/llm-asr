package org.llmasr.minimal

import android.os.Handler
import android.widget.EditText
import org.llmasr.minimal.tts.AndroidSpeechClient
import org.llmasr.minimal.tts.SystemReadAloud
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Actual Main + ReadAloudUi + owner actions; synthetic SDK endpoint, no Android/device claim. */
object ReadAloudDraftTest {
    @JvmStatic fun main(args: Array<String>) {
        val mode = args.single()
        NavigationContractTest.Fixture().use { f ->
            val a = f.main(null); AndroidSpeechClient.reset()
            val ui = MainActivity::class.java.getDeclaredField("readAloudUi").apply { isAccessible = true }.get(a) as ReadAloudUi
            val changed = java.util.concurrent.Semaphore(0)
            val worker = AtomicReference<Thread>()
            val failure = AtomicReference<Throwable>()
            val owner = SystemReadAloud(f.owner, { AndroidSpeechClient(a.applicationContext) }, Runnable { changed.release() })
            ReadAloudUi::class.java.getDeclaredField("system").apply { isAccessible = true }.set(ui, owner)
            fun render() { MainActivity::class.java.getDeclaredMethod("refresh").apply { isAccessible = true }.invoke(a) }
            fun waitState(state: SystemReadAloud.State) {
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (owner.state() != state && System.nanoTime() < end) changed.tryAcquire(100, TimeUnit.MILLISECONDS)
                check(owner.state() == state, "controlled owner reached $state")
            }
            fun runJob() {
                val job = f.jobs.removeAt(0)
                Thread({ try { job.run() } catch (t: Throwable) { failure.set(t) } }, "synthetic-ui-sdk-worker").also { worker.set(it); it.start() }
            }
            fun join() { worker.get()?.join(3000); check(worker.get()?.isAlive != true, "real UI SDK worker released"); failure.get()?.let { throw AssertionError("worker failure", it) } }
            NavigationContractTest.click(a, "朗读"); Handler.drain()
            NavigationContractTest.click(a, "Android 系统 TTS · 第三方引擎"); Handler.drain()
            val editor = ReadAloudUi::class.java.getDeclaredField("field").apply { isAccessible = true }.get(ui) as EditText
            editor.setText("合成快照甲"); render()
            val pending = mode == "pending-edit"
            AndroidSpeechClient.delayedInit = pending
            NavigationContractTest.click(a, "开始朗读"); runJob()
            try {
                if (pending) {
                    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                    while (AndroidSpeechClient.last == null && System.nanoTime() < end) changed.tryAcquire(20, TimeUnit.MILLISECONDS)
                    check(AndroidSpeechClient.last!!.initEntered.await(3, TimeUnit.SECONDS), "prepare init blocked before READY")
                    editor.setText("合成新稿乙")
                    AndroidSpeechClient.last!!.ready!!.invoke(true)
                    check(owner.state() == SystemReadAloud.State.STOPPING || owner.state() == SystemReadAloud.State.STOPPED,
                        "editing pending prepare must revoke immediately")
                    join(); check(AndroidSpeechClient.texts.isEmpty(), "pending edit never submits snapshot")
                } else {
                    waitState(SystemReadAloud.State.READY); render()
                    val old = NavigationContractTest.find(a.content, "确认系统朗读")
                    when (mode) {
                        "ready-edit" -> editor.setText("合成新稿乙")
                        "clear" -> editor.setText("")
                        "edit-back", "new-prepare" -> { editor.setText("合成新稿乙"); editor.setText("合成快照甲") }
                        "switch-edit" -> { editor.setText("合成新稿乙"); NavigationContractTest.click(a, "MeloTTS · 离线") }
                        "poison" -> AndroidSpeechClient.stopOk = false
                        else -> throw AssertionError("unknown draft test")
                    }
                    if (mode == "poison") {
                        ui.stop(); join(); render()
                        check(f.owner.isPoisoned(), "stop failure isolates coordinator")
                        check(NavigationContractTest.visibleText(a.content).contains("完整重启"), "isolated read-aloud must show restart recovery")
                        check(!NavigationContractTest.find(a.content, "开始朗读").isEnabled, "isolated page rejects new work")
                    } else {
                        check(owner.state() != SystemReadAloud.State.READY, "edit invalidates READY before old confirmation")
                        old.performClick()
                        ui.stop(); join()
                        check(AndroidSpeechClient.texts.isEmpty(), "edited draft old confirmation must submit zero text")
                        if (mode == "new-prepare") {
                            editor.setText("合成新稿乙"); render()
                            NavigationContractTest.click(a, "开始朗读"); runJob(); waitState(SystemReadAloud.State.READY); render()
                            check(NavigationContractTest.visibleText(a.content).contains("固定合成本地声线"), "new voice shown before fresh confirmation")
                            NavigationContractTest.click(a, "确认系统朗读"); join()
                            check(AndroidSpeechClient.texts == listOf("合成新稿乙"), "fresh prepare and explicit confirm send only current draft once")
                        }
                    }
                }
            } finally { ui.stop(); AndroidSpeechClient.last?.ready?.invoke(false); join(); a.onPause(); a.onDestroy(); AndroidSpeechClient.enabled = false }
        }
        println("PASS actual UI draft/recovery $mode")
    }
    private fun check(ok: Boolean, message: String) { if (!ok) throw AssertionError(message) }
}
