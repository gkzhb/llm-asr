package org.llmasr.minimal.ime

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import org.llmasr.minimal.asr.InferenceAdapter
import org.llmasr.minimal.asr.TranscriptOptions
import org.llmasr.minimal.audio.ForegroundRecorder
import org.llmasr.minimal.audio.RecordingControl
import org.llmasr.minimal.audio.WaveInput
import org.llmasr.minimal.diagnostics.RuntimeLogSource
import org.llmasr.minimal.model.ModelRepository
import org.llmasr.minimal.model.ModelAccess
import org.llmasr.minimal.model.ModelReadiness
import org.llmasr.minimal.platform.OperationContext
import org.llmasr.minimal.task.RequestContext
import org.llmasr.minimal.transcription.LiveRecordingEvents
import org.llmasr.minimal.transcription.LiveRecordingSession

/** Application-context-only adapter; no Service, View, report or text store. */
class ImeBackend @JvmOverloads constructor(private val context: OperationContext?, private val modelRepository: ModelRepository?,
    private val inference: InferenceAdapter?, private val modelAccess: ModelAccess,
    private val liveSession: LiveRecordingSession? = null,
    private val options: () -> TranscriptOptions = { TranscriptOptions.OFF }) : ImeController.Backend {
    override fun transcriptOptions(): TranscriptOptions = options()
    private var modelBinding: ModelAccess.Binding? = null
    private var generation: String? = null
    private var captureEpoch = 0L
    private var preparation: ModelAccess.PreparationControl? = null
    @Throws(IOException::class)
    override fun requireModelReady() { modelAccess.requireResidentReady() }
    @Throws(Exception::class)
    override fun qualify(control: RecordingControl, progress: ImeController.Preparation) {
        modelBinding = modelAccess.pin()
        val gate = object : ModelAccess.PreparationControl {
            private var reserved = false
            override fun cancelled(): Boolean = control.cancelled()
            // Recording cancellation and proof reservation have one short linearization point.
            // Once reserved, valid durable proof may survive cancel, but microphone intent cannot.
            override fun reserve(ready: ModelReadiness, token: ModelReadiness.VerifyToken): Boolean = synchronized(control) {
                if (reserved || control.cancelled() || !ready.accepts(token)) false
                else { reserved = true; true }
            }
            override fun succeed(ready: ModelReadiness, token: ModelReadiness.VerifyToken): Boolean =
                reserved && ready.commitVerified(token)
        }
        preparation = gate
        modelAccess.qualifyCapture(gate) { progress.update(it) }
        generation = modelAccess.readyGeneration()
        captureEpoch = modelAccess.captureEpoch()
    }
    @Throws(Exception::class)
    override fun prepare(control: RecordingControl, progress: ImeController.Preparation) {
        modelAccess.loadForCapture(preparation ?: throw IOException("模型资格尚未核验"),
            modelAccess.configPath(File(modelRepository!!.modelDir(), "config.json").absolutePath),
            modelAccess.cachePath(context!!.cacheDir()!!.absolutePath)) { progress.update(it) }
        if (generation != modelAccess.readyGeneration()) throw IOException("模型世代已变化")
    }
    override fun captureLive(request: RequestContext, control: RecordingControl, language: String?, events: LiveRecordingEvents) =
        captureLiveWithContext(request, control, language, events, "")

    override fun captureLiveWithContext(request: RequestContext, control: RecordingControl, language: String?, events: LiveRecordingEvents, hotwords: String) {
        // ImeController qualified, pinned and prepared this same selection on this worker.
        if (generation != modelAccess.readyGeneration()) throw IOException("模型世代已变化")
        val session = liveSession ?: throw IOException("实时预览不可用，未开始录音")
        session.run(request, RuntimeLogSource.IME, language, { context!!.filesDir() }, {
            modelAccess.configPath(File(modelRepository!!.modelDir(), "config.json").absolutePath) to
                modelAccess.cachePath(context!!.cacheDir()!!.absolutePath)
        }, control, { true }, events, hotwords) // CaptureGate + turn checks are in the events, not under a worker lock.
    }
    @Throws(IOException::class)
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    override open fun capture(control: RecordingControl?, progress: ImeController.Progress?): ByteArray? {
        val target = progress!!
        return ForegroundRecorder.capture(control) { seconds -> target.update(seconds) }
    }
    @Throws(IOException::class)
    override fun captureWithStart(control: RecordingControl, progress: ImeController.Progress, gate: RecordingControl.StartGate): ByteArray? {
        return ForegroundRecorder.capture(control, { seconds -> progress.update(seconds) }, RecordingControl.StartGate { hardware ->
            gate.start { modelAccess.startEarlyCapture(captureEpoch) { hardware.run(); true } }
        })
    }
    @Throws(Exception::class)
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS", "PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    override open fun transcribe(request: RequestContext?, wav: ByteArray?, language: String?): String? =
        transcribeRequest(request, wav, language, "")

    override fun transcribeWithContext(request: RequestContext, wav: ByteArray?, language: String?, hotwords: String): String? =
        if (hotwords.isEmpty()) transcribe(request, wav, language) else transcribeRequest(request, wav, language, hotwords)

    private fun transcribeRequest(request: RequestContext?, wav: ByteArray?, language: String?, hotwords: String): String? {
        if (generation != modelAccess.readyGeneration()) throw IOException("模型世代已变化")
        modelAccess.requireResidentReady()
        val targetRequest = request
        val files = context!!.filesDir()
        val inputWav = File(files, "input-" + targetRequest!!.requestId + ".wav")
        targetRequest.inputWav = inputWav
        val input = ByteArrayInputStream(wav)
        var primary: Throwable? = null
        try {
            WaveInput.canonicalize(input, targetRequest.inputWav)
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            if (primary == null) input.close()
            else try { input.close() } catch (closeFailure: Throwable) { (primary as java.lang.Throwable).addSuppressed(closeFailure) }
        }
        val targetInference = inference
        val source = RuntimeLogSource.IME
        val requestId = targetRequest.requestId
        val config = modelAccess.configPath(File(modelRepository!!.modelDir(), "config.json").absolutePath)
        val wavPath = targetRequest.inputWav!!.absolutePath
        val selectedLanguage = language
        val cache = modelAccess.cachePath(context.cacheDir()!!.absolutePath)
        val result = targetInference!!.transcribeContext(source, requestId, config, wavPath, selectedLanguage, cache, hotwords)
        return result.display
    }
    @Throws(IOException::class)
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    override open fun cleanup(request: RequestContext?) {
        try {
            if (request!!.inputWav != null && request.inputWav!!.exists() && !request.inputWav!!.delete())
                throw IOException("无法删除临时录音；下次启动将重试清理")
        } finally {
            generation = null; preparation = null
            val binding = modelBinding; modelBinding = null
            try { modelAccess.unpin(binding) } finally { modelAccess.finishSelectionSnapshot() }
        }
    }
}
