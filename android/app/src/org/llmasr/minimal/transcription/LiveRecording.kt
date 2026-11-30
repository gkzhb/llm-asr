package org.llmasr.minimal.transcription

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.locks.LockSupport
import org.llmasr.minimal.audio.ForegroundRecorder
import org.llmasr.minimal.audio.PcmWave
import org.llmasr.minimal.audio.RecordingControl
import org.llmasr.minimal.audio.SpeechSegmenter

/** One capture producer; one existing inference worker. Only the latter owns the scorer and sink. */
internal class LiveRecording(private val control: RecordingControl, private val eligible: () -> Boolean) {
    interface ScoreStream : AutoCloseable { fun score(frame: ShortArray, count: Int): Float }
    fun checkActive() = synchronized(control) {
        if (control.cancelled() || !eligible()) {
            control.cancel()
            throw CancellationException("已停止实时录音或发布；已追加文本保留")
        }
    }

    /** Publish/cancel serialized on the same owner gate; ResultState protects text/revision. */
    fun publish(action: () -> Boolean) = synchronized(control) {
        checkActive()
        checkCapture()
        if (!action()) throw IOException("部分失败：文本或录音会话已变化，保留当前文本")
    }

    /** Called after run() joined the capture thread and the caller closed its scorer. */
    fun claimSuccess() = synchronized(control) {
        checkActive()
        checkCapture()
        if (!control.tryCommitInference()) throw CancellationException("实时录音未完成；已追加文本保留")
    }

    /** Report IO is outside the gate; append only after it succeeds. */
    fun finishText(action: () -> Unit) = synchronized(control) {
        check(control.committed())
        action()
    }

    private val handoff = Handoff()
    fun checkCapture() { handoff.failure()?.let { throw it } }

    fun run(capture: (RecordingControl.StartGate, ForegroundRecorder.PcmSink) -> Int, segmenter: SpeechSegmenter) {
        handoff.consumer = Thread.currentThread()
        val producer = Thread({
            try {
                val count = capture({ start -> synchronized(control) { eligible() && control.start(start) } }, { start, pcm, count ->
                    // Hardware start and the consumer check actual platform permission. Hot PCM
                    // only observes local cancellation (including Activity lifecycle invalidation).
                    if (control.cancelled()) throw CancellationException("实时录音已取消")
                    handoff.offer(start, pcm, count)
                })
                check(control.released()) { "capture returned before release" }
                synchronized(control) {
                    if (control.cancelled()) throw CancellationException("实时录音已取消")
                    handoff.complete(count)
                }
            } catch (failure: Throwable) {
                handoff.end(0, failure)
            }
        }, "app-live-capture")
        producer.start()
        try {
            handoff.consume(segmenter)
        } finally {
            control.stop()
            segmenter.cancel()
            joinCapture(producer)
        }
    }

    private fun joinCapture(producer: Thread) {
        // Neither interrupt nor a join timeout means the microphone was released.
        var interrupted = Thread.interrupted()
        while (producer.isAlive) {
            try { producer.join() } catch (ignored: InterruptedException) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private class Slot(val pcm: ShortArray = ShortArray(1600), var start: Int = 0, var count: Int = 0)
    private class End(val count: Int, val failure: Throwable?)
    private inner class Handoff {
        lateinit var consumer: Thread
        private val ring = Array(16) { Slot() }
        @Volatile private var head = 0
        @Volatile private var tail = 0
        @Volatile private var terminal: End? = null
        private var received = 0 // Only the producer owns the unpublished partial slot.
        private var pending = 0
        private val width = ring[0].pcm.size

        fun offer(start: Int, pcm: ShortArray, count: Int) {
            require(start == received && count in 1..pcm.size && count <= PcmWave.MAX_SAMPLES - received) {
                "无效的实时录音 PCM 范围"
            }
            // Includes both the in-use consumer slot and the unpublished producer tail.
            if (count > (ring.size - (tail - head)) * width - pending) {
                val overflow = IOException("部分失败：实时录音缓冲已满，未继续转写")
                end(0, overflow)
                throw overflow
            }
            var used = 0
            while (used < count) {
                val slot = ring[tail % ring.size]
                if (pending == 0) slot.start = start + used
                val n = minOf(count - used, width - pending)
                pcm.copyInto(slot.pcm, pending, used, used + n)
                used += n
                pending += n
                if (pending == width) publishSlot()
            }
            received += count
        }

        private fun publishSlot() {
            ring[tail % ring.size].count = pending
            pending = 0
            tail++ // Release all slot fields; later reuse requires the consumer head advance.
            LockSupport.unpark(consumer)
        }

        fun complete(count: Int) {
            require(received == count) { "实时录音最终样本数不符" }
            if (pending != 0) publishSlot()
            end(count, null)
        }

        fun failure(): Throwable? = terminal?.failure

        fun end(count: Int, failure: Throwable?) {
            // The sole producer may later report a wrapper/cleanup error; overflow stays the root cause.
            if (terminal == null) terminal = End(count, failure)
            LockSupport.unpark(consumer)
        }

        fun consume(segmenter: SpeechSegmenter) {
            while (true) {
                checkActive()
                val end = terminal
                end?.failure?.let { throw it }
                if (head != tail) {
                    val slot = ring[head % ring.size]
                    segmenter.append(slot.start, slot.pcm, slot.count)
                    head++
                } else if (end != null) {
                    if (end.count < PcmWave.MIN_SAMPLES) throw IOException("录音不足0.1秒，请重新录制")
                    segmenter.finish(end.count)
                    return
                } else {
                    LockSupport.parkNanos(this, 20_000_000L)
                    if (Thread.currentThread().isInterrupted) throw CancellationException("实时录音已取消")
                }
            }
        }
    }
}
