package org.llmasr.minimal.tts

import org.llmasr.minimal.task.TaskCoordinator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.Executors

object MeloProviderRequestTest {
    private fun wait(latch: CountDownLatch) { check(latch.await(4, TimeUnit.SECONDS)) { "bounded latch" } }
    @JvmStatic fun main(args: Array<String>) {
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "provider-test-worker") }
        val tasks = TaskCoordinator(executor)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        val owner = MeloProviderRequest(tasks) { _, cancelled -> entered.countDown(); wait(release); if (cancelled.asBoolean) throw java.util.concurrent.CancellationException(); shortArrayOf(-32768, -1, 0, 32767) }
        val thread = Thread {
            try {
                val result = owner.run(byteArrayOf(65), { _, _ -> throw AssertionError("cancel delivered") }, { success -> check(!success) })
                check(!result)
            } catch (t: Throwable) { error.set(t) }
        }
        try {
            thread.start(); wait(entered)
            var busyFinished = false
            check(!MeloProviderRequest(tasks) { _, _ -> throw AssertionError("overlap") }.run(byteArrayOf(66), { _, _ -> true }, { check(!it); busyFinished = true }))
            check(busyFinished)
            owner.stop()
            thread.join(4000); check(!thread.isAlive)
            check(tasks.isBusy()) { "stop must not release running native owner" }
            check(!tasks.submit { throw AssertionError("early reuse") })
            release.countDown(); tasks.awaitFree(); error.get()?.let { throw it }
            val delivered = MeloProviderRequest(tasks) { _, _ -> shortArrayOf(-32768, -1, 0, 32767) }
            var finishHeld = false
            val caller = Thread.currentThread()
            check(delivered.run(byteArrayOf(67), { pcm, _ ->
                check(Thread.currentThread() === caller); check(pcm.contentEquals(shortArrayOf(-32768, -1, 0, 32767)))
                check(tasks.isBusy()); true
            }, { success -> check(success); finishHeld = tasks.isBusy(); check(Thread.currentThread() === caller) }))
            check(!finishHeld) { "successful callback terminal must follow own release" }; tasks.awaitFree()
            delivered.destroy()
            check(!delivered.run(byteArrayOf(68), { _, _ -> throw AssertionError("destroyed delivered") }, { check(!it) }))
            val same = MeloProviderRequest(tasks) { _, _ -> throw AssertionError("reentrant generation") }
            tasks.withOwnership { check(!same.run(byteArrayOf(69), { _, _ -> true }, { check(!it) })); true }
            val settingsValues = arrayOfNulls<Int>(1)
            val settings = MeloPauseSettings(object : MeloPauseSettings.Store {
                override fun read() = settingsValues[0]
                override fun commit(milliseconds: Int): Boolean { settingsValues[0] = milliseconds; return true }
            })
            check(settings.milliseconds() == 100)
            for (value in 0..200 step 25) { check(settings.set(value)); check(settings.milliseconds() == value) }
            for (bad in listOf(-25, 1, 201, 225, Int.MAX_VALUE)) check(!settings.set(bad))
            settingsValues[0] = 99; check(settings.milliseconds() == 100)
            check(settings.reset()); check(settings.milliseconds() == 100)
            check(MeloReadAloud.encode("好".repeat(192))?.size == 576)
            check(MeloReadAloud.encode("好".repeat(193)) == null)
            check(MeloReadAloud.encode("\uD800") == null)
            check(MeloReadAloud.encode("\u0000") == null)
            val denied = MeloPauseSettings(object : MeloPauseSettings.Store {
                override fun read(): Int? = throw IllegalStateException("synthetic storage denial")
                override fun commit(milliseconds: Int) = false
            })
            check(denied.milliseconds() == 100 && !denied.set(25))
            check(MeloPauseSettings.frames(25, 3) == 1654)
            check(MeloPauseSettings.frames(25, 5) == 2756)
            println("PASS provider actual worker cancel/no-early-lease/cross-instance/busy/self-reentry/callback-thread and pause persistence")
        } finally {
            release.countDown(); owner.stop(); thread.join(4000); executor.shutdown(); check(executor.awaitTermination(4, TimeUnit.SECONDS))
        }
    }
}
