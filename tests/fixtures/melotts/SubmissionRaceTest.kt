package org.llmasr.minimal.tts

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.llmasr.minimal.task.TaskCoordinator

/** Actual owner uses a client gate immediately before the same production admission CAS. */
object SubmissionRaceTest {
    @JvmStatic fun main(args: Array<String>) {
        val atAdmission = CountDownLatch(1); val releaseAdmission = CountDownLatch(1)
        val atStop = CountDownLatch(1); val releaseStop = CountDownLatch(1)
        val returned = CountDownLatch(1); val failure = AtomicReference<Throwable>()
        var sends = 0
        var signal: SystemReadAloud.Submission? = null
        val client = object : SystemReadAloud.Client {
            override fun bindRequest(submission: SystemReadAloud.Submission) { signal = submission }
            override fun initialize(ready: (Boolean) -> Unit) { ready(true) }
            override fun configure(rate: Float, pitch: Float) = true
            override fun speak(text: String, id: String, complete: (String, Boolean) -> Unit): Boolean { sends++; return true }
            override fun submit(text: String, id: String, submission: SystemReadAloud.Submission, complete: (String, Boolean) -> Unit): Boolean {
                if (args.single() == "before") {
                    atAdmission.countDown(); check(releaseAdmission.await(3, TimeUnit.SECONDS), "release admission")
                }
                if (!submission.admit()) return false
                val result = speak(text, id, complete)
                atAdmission.countDown()
                return result
            }
            override fun stop(): Boolean { atStop.countDown(); check(releaseStop.await(3, TimeUnit.SECONDS), "release stop"); return true }
            override fun shutdown() = Unit
        }
        val tasks = TaskCoordinator { job -> Thread { try { job.run() } catch (t: Throwable) { failure.set(t) } finally { returned.countDown() } }.start() }
        val owner = SystemReadAloud(tasks, { client }, Runnable {})
        check(owner.start("固定提交仲裁测试", 1f, 1f) { true }, "start")
        try {
            check(atAdmission.await(3, TimeUnit.SECONDS), "exact admission seam entered")
            val callbackDone = CountDownLatch(1)
            Thread({ if (args.single() == "before") owner.stop() else signal!!.cancel(); callbackDone.countDown() }, "synthetic-focus-main").start()
            check(callbackDone.await(200, TimeUnit.MILLISECONDS), "cancel must be nonblocking even with SDK work")
            releaseAdmission.countDown()
            check(atStop.await(1, TimeUnit.SECONDS), "cancel without engine callback must wake worker promptly")
            check(tasks.isBusy(), "blocked real stop retains shared owner")
            check(!tasks.submit { throw AssertionError("mic overlap") }, "no new recording while stop blocks")
            if (args.single() == "before") check(sends == 0 && !owner.wasSubmitted(), "pre-admission cancel must submit zero text")
            else check(sends == 1 && owner.wasSubmitted(), "post-admission cancel must retain sent fact")
        } finally { releaseAdmission.countDown(); releaseStop.countDown(); check(returned.await(3, TimeUnit.SECONDS), "actual worker exit") }
        failure.get()?.let { throw AssertionError("worker failure", it) }
        check(!tasks.isBusy() && owner.state() == SystemReadAloud.State.STOPPED, "stop shutdown before release")
        println("PASS exact owner admission ${args.single()}")
    }
    private fun check(ok: Boolean, message: String) { if (!ok) throw AssertionError(message) }
}
