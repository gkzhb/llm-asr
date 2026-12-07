import org.llmasr.minimal.task.TaskCoordinator
import org.llmasr.minimal.tts.MeloReadAloud
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Production coordinator/request ownership, gated fake synth/player. Not Android playback. */
object MeloReadAloudTest {
    private fun require(value: Boolean, message: String) { if (!value) throw AssertionError(message) }
    private fun await(latch: CountDownLatch) = require(latch.await(4, TimeUnit.SECONDS), "gate not reached")
    @JvmStatic fun main(args: Array<String>) {
        cancelledBeforeRun()
        cancelledDuringSynthesis()
        successAndValidation()
        println("MeloTTS request lifecycle contracts passed")
    }
    private fun cancelledBeforeRun() {
        val queue = ArrayDeque<Runnable>()
        val tasks = TaskCoordinator(queue::add)
        val aloud = MeloReadAloud(tasks, { _, _ -> throw AssertionError("synth after stop") },
            { _, _ -> throw AssertionError("play after stop") }, {})
        require(aloud.start("一二三") { true }, "pre-run admission rejected")
        aloud.stop()
        require(tasks.isBusy(), "early owner release")
        queue.remove().run()
        require(!tasks.isBusy() && aloud.state() == MeloReadAloud.State.STOPPED, "stop did not settle")
    }
    private fun cancelledDuringSynthesis() {
        val foreground = AtomicBoolean(true)
        val entered = CountDownLatch(1)
        val leave = CountDownLatch(1)
        val plays = AtomicInteger()
        val tasks = TaskCoordinator()
        val failure = AtomicReference<Throwable>()
        val aloud = MeloReadAloud(tasks, { _, cancel ->
            try {
                entered.countDown()
                await(leave)
                if (!cancel.asBoolean) throw AssertionError("synth cancellation not observable")
                shortArrayOf(42)
            } catch (error: Throwable) {
                failure.set(error)
                throw error
            }
        }, { _, _ -> plays.incrementAndGet(); Unit }, {})
        require(aloud.start("停止后不播放", foreground::get), "foreground rejected")
        try {
            await(entered)
            foreground.set(false)
            aloud.stop()
            require(!aloud.start("禁止覆盖运行任务") { true }, "second task accepted before drain")
            require(aloud.state() == MeloReadAloud.State.STOPPING && tasks.isBusy(), "stop falsely declared done")
        } finally { leave.countDown() }
        tasks.awaitFree()
        failure.get()?.let { throw AssertionError("worker assertion failed", it) }
        require(plays.get() == 0 && aloud.state() == MeloReadAloud.State.STOPPED, "late PCM escaped")
    }
    private fun successAndValidation() {
        val queue = ArrayDeque<Runnable>()
        val tasks = TaskCoordinator(queue::add)
        val plays = AtomicInteger()
        val aloud = MeloReadAloud(tasks, { text, cancel ->
            require(!cancel.asBoolean && String(text, StandardCharsets.UTF_8) == "朗读 test", "wrong input snapshot")
            shortArrayOf(8, 9)
        }, { pcm, gate -> gate.run(); require(pcm.size == 2, "wrong PCM"); plays.incrementAndGet(); Unit }, {})
        require(!aloud.start(" ") { true } && !aloud.start("中文".repeat(100)) { true } &&
            !aloud.start("\uD800") { true } && !aloud.start("a\u0000b") { true } &&
            !aloud.start("已离页") { false } && queue.isEmpty(), "invalid text or inactive page admitted")
        require(aloud.start("朗读 test") { true }, "valid start rejected")
        queue.remove().run()
        require(!tasks.isBusy() && aloud.state() == MeloReadAloud.State.DONE && plays.get() == 1, "completion not truthful")
    }
}
