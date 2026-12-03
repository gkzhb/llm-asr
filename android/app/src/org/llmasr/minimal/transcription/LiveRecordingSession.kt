package org.llmasr.minimal.transcription

import java.io.File
import java.io.IOException
import org.llmasr.minimal.asr.InferenceAdapter
import org.llmasr.minimal.audio.ForegroundRecorder
import org.llmasr.minimal.audio.PcmWave
import org.llmasr.minimal.audio.RecordingControl
import org.llmasr.minimal.audio.SpeechSegmenter
import org.llmasr.minimal.diagnostics.RuntimeLogSource
import org.llmasr.minimal.model.InferenceBackend
import org.llmasr.minimal.model.ModelAccess
import org.llmasr.minimal.task.RequestContext
import org.llmasr.minimal.task.TaskCoordinator

/** One live request on the coordinator's worker, with an independently draining microphone.
 * Caller holds the model binding through request cleanup and owns presentation/terminal admission.
 * Dispatch to a platform gate BEFORE entering the model or RecordingControl monitor. */
class LiveRecordingSession(private val access: ModelAccess, private val inference: InferenceAdapter?,
    private val coordinator: TaskCoordinator?, private val open: Scorer) {
    interface ScoreStream : AutoCloseable { fun score(frame: ShortArray, count: Int): Float }
    fun interface Scorer { fun open(control: RecordingControl, config: String, cache: String, backend: InferenceBackend): ScoreStream }

    @JvmOverloads fun run(ctx: RequestContext, source: RuntimeLogSource, language: String?, files: () -> File?,
        paths: () -> Pair<String, String>, control: RecordingControl, eligible: () -> Boolean, events: LiveRecordingEvents,
        hotwords: String = "") {
        val work = LiveRecording(control, eligible)
        work.checkActive()
        val generation = access.requireLiveResidentReady()
        val backend = access.executionBackend()
        val (config, cache) = paths()
        work.checkActive()
        val completed = access.withLiveScorer {
            val stream = open.open(control, config, cache, backend)
            withScorer(stream) {
                val wav = File(files(), "input-" + ctx.requestId + ".wav")
                ctx.inputWav = wav
                transcribe(ctx, source, language, wav, control, work, stream, config, cache, generation, backend, events, hotwords)
            }
        }
        events.complete(completed, work::claimSuccess)
    }

    private fun <T> withScorer(stream: ScoreStream, action: () -> T): T {
        var primary: Throwable? = null
        try { return action() }
        catch (failure: Throwable) { primary = failure; throw failure }
        finally {
            try { stream.close() } catch (cleanup: Throwable) {
                access.poison()
                coordinator!!.poison()
                if (primary == null) throw cleanup
                if (primary !== cleanup && primary.suppressed.none { it === cleanup }) primary.addSuppressed(cleanup)
            }
        }
    }

    private fun transcribe(ctx: RequestContext, source: RuntimeLogSource, language: String?, wav: File,
        control: RecordingControl, work: LiveRecording, stream: ScoreStream, config: String, cache: String,
        generation: String, backend: InferenceBackend, events: LiveRecordingEvents, hotwords: String): Int {
        var completed = 0
        // Experimental mechanics, not calibrated VAD thresholds or a quality claim.
        val policy = SpeechSegmenter.Policy(.65f, .35f, 2, 8, 512, 1024, 1600, 96000)
        val segments = SpeechSegmenter(policy, { frame, count ->
            work.checkActive()
            work.checkCapture()
            stream.score(frame, count)
        }, { segment ->
            work.checkActive()
            work.checkCapture()
            if (segment.pcm.size < PcmWave.MIN_SAMPLES) throw IOException("部分失败：有效语音段不足0.1秒；已追加文本保留")
            val pcm = PcmWave()
            check(pcm.append(segment.pcm, segment.pcm.size) == segment.pcm.size)
            wav.writeBytes(pcm.finish())
            work.checkActive()
            work.checkCapture()
            val response = inference!!.transcribeContext(source, ctx.requestId, config, wav.absolutePath, language, cache, hotwords)
            work.checkCapture()
            events.segment(LiveRecordingEvents.Segment(segment.ordinal, segment.voiceStart, segment.voiceEnd, response.display), work::publish)
            completed++
        })
        events.capturing(backend)
        work.run({ gate, sink ->
            ForegroundRecorder.captureLive(control, { _ -> }, { start ->
                events.start { access.startCapture(generation) { gate.start(start) } }
            }, sink)
        }, segments)
        return completed
    }
}
