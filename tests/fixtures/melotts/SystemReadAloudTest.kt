package org.llmasr.minimal.tts

import org.llmasr.minimal.task.TaskCoordinator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Real coordinator + owner. Fixed synthetic strings only; no Android/service/device claims. */
object SystemReadAloudTest {
    private class Fake : SystemReadAloud.Client {
        val entered = CountDownLatch(1)
        val stopEntered = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        var blockStop = false
        var stopOk = true
        var ready = true
        var configured = true
        var accepted = true
        var autoComplete = true
        var rates = mutableListOf<Pair<Float, Float>>()
        var calls = mutableListOf<String>()
        var id = ""
        var text = ""
        var callback: ((String, Boolean) -> Unit)? = null
        var initCallback: ((Boolean) -> Unit)? = null
        override fun initialize(ready: (Boolean) -> Unit) { calls.add("init"); initCallback = ready; ready(this.ready) }
        override fun configure(rate: Float, pitch: Float): Boolean { calls.add("configure"); rates.add(rate to pitch); return configured }
        override fun speak(text: String, id: String, complete: (String, Boolean) -> Unit): Boolean {
            calls.add("speak"); this.text = text; this.id = id; callback = complete; entered.countDown()
            if (autoComplete) complete(id, true)
            return accepted
        }
        override fun stop(): Boolean { calls.add("stop"); stopEntered.countDown(); if (blockStop) check(releaseStop.await(3, TimeUnit.SECONDS), "test unblock stop"); return stopOk }
        override fun shutdown() { calls.add("shutdown") }
    }
    private class Rig(val client: Fake = Fake()) : AutoCloseable {
        val failure = AtomicReference<Throwable>()
        val worker = AtomicReference<Thread>()
        val tasks = TaskCoordinator { job -> Thread({ try { job.run() } catch (t: Throwable) { failure.set(t) } }, "synthetic-system-worker").also { worker.set(it); it.start() } }
        val owner = SystemReadAloud(tasks, { client }, Runnable {})
        val visible = AtomicBoolean(true)
        fun start(rate: Float = 1f, pitch: Float = 1f) = owner.start("合成测试文字", rate, pitch, visible::get)
        fun await() { worker.get()?.join(4000); check(worker.get()?.isAlive != true, "actual system worker exit"); failure.get()?.let { throw AssertionError("worker failure", it) } }
        override fun close() { visible.set(false); owner.stop(); client.releaseStop.countDown(); await() }
    }
    @JvmStatic fun main(args: Array<String>) {
        Rig().use { r ->
            check(r.start(0.75f, 1.5f), "valid start"); r.await()
            check(r.client.rates == listOf(0.75f to 1.5f), "both system parameters passed exactly")
            check(r.client.calls == listOf("init", "configure", "speak", "stop", "shutdown"), "SDK lifecycle and release ordering")
            check(r.owner.state() == SystemReadAloud.State.DONE && !r.tasks.isBusy(), "success owner released")
        }
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, 0f, 0.49f, 2.01f)) Rig().use { r ->
            check(!r.start(bad, 1f) && !r.start(1f, bad), "invalid finite ranges rejected")
            check(r.client.calls.isEmpty(), "invalid parameters never initialize")
        }
        Rig().use { r ->
            check(!r.owner.start("", 1f, 1f, r.visible::get), "empty text rejected")
            r.visible.set(false); check(!r.start(), "invisible start denied before initialize")
        }
        for (failure in listOf("init", "configure", "speak")) Rig().use { r ->
            if (failure == "init") r.client.ready = false
            if (failure == "configure") r.client.configured = false
            if (failure == "speak") r.client.accepted = false
            check(r.start(), "request admitted"); r.await()
            check(r.owner.state() == SystemReadAloud.State.FAILED, "SDK failure fixed state")
            check(r.client.calls.takeLast(2) == listOf("stop", "shutdown") && !r.tasks.isBusy(), "failure releases client before owner")
            if (failure != "speak") check("speak" !in r.client.calls, "failed init/config never sends text")
        }
        Rig().use { r ->
            r.client.autoComplete = false; r.client.blockStop = true
            check(r.start() && r.client.entered.await(3, TimeUnit.SECONDS), "current utterance entered")
            check(!r.start(), "no overlapping system owner")
            r.client.callback!!("wrong-generation", true)
            check(!r.client.stopEntered.await(150, TimeUnit.MILLISECONDS) && r.tasks.isBusy(), "wrong utterance callback cannot release")
            r.owner.stop()
            check(r.client.stopEntered.await(3, TimeUnit.SECONDS) && r.tasks.isBusy(), "stop retains shared ownership through actual call")
            check(!r.tasks.submit { throw AssertionError("overlap") }, "other engine cannot overtake stopping SDK")
            r.client.releaseStop.countDown(); r.await()
            check(r.owner.state() == SystemReadAloud.State.STOPPED && !r.tasks.isBusy(), "stop/shutdown release owner")
            r.client.callback!!(r.client.id, true)
            check(r.owner.state() == SystemReadAloud.State.STOPPED, "old callback cannot rewrite terminal")
        }
        Rig().use { r ->
            r.client.autoComplete = false; check(r.start() && r.client.entered.await(3, TimeUnit.SECONDS), "background test entered")
            r.visible.set(false); r.await()
            check(r.owner.state() == SystemReadAloud.State.STOPPED, "background revokes current speech")
        }
        run {
            val client = Fake()
            val changed = java.util.concurrent.Semaphore(0)
            val tasks = TaskCoordinator()
            val owner = SystemReadAloud(tasks, { client }, Runnable { changed.release() })
            check(owner.prepare("固定确认文本", 1f, 1f) { true }, "prepare without send")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (owner.state() != SystemReadAloud.State.READY && System.nanoTime() < deadline) changed.tryAcquire(100, TimeUnit.MILLISECONDS)
            check(owner.state() == SystemReadAloud.State.READY && "speak" !in client.calls, "READY local voice before text send")
            owner.confirm(); tasks.awaitFree()
            check(client.calls.count { it == "speak" } == 1 && owner.wasSubmitted(), "explicit confirmation sends only once")
        }
        run {
            val jobs = java.util.ArrayDeque<Runnable>()
            val tasks = TaskCoordinator(jobs::add)
            val client = Fake()
            val owner = SystemReadAloud(tasks, { client }, Runnable {})
            check(owner.start("排队合成测试", 1f, 1f) { true }, "queued owner admitted")
            owner.stop(); check(tasks.isBusy(), "queued cancel retains worker owner")
            jobs.remove().run()
            check(client.calls.isEmpty() && owner.state() == SystemReadAloud.State.STOPPED && !tasks.isBusy(), "queued cancel never initializes service")
        }
        Rig().use { r ->
            r.client.stopOk = false; check(r.start(), "stop failure admitted"); r.await()
            check(r.tasks.isPoisoned() && r.owner.state() == SystemReadAloud.State.FAILED, "unconfirmed SDK stop quarantines overlap")
            check(!r.start() && r.client.calls.last() == "shutdown", "shutdown always attempted after failed stop")
        }
        println("PASS system read-aloud generation parameters cancellation ownership contracts")
    }
    private fun check(value: Boolean, message: String) { if (!value) throw AssertionError(message) }
}
