package org.llmasr.minimal.transcription

import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.CancellationException
import org.llmasr.minimal.asr.InferenceAdapter
import org.llmasr.minimal.asr.TranscriptOptions
import org.llmasr.minimal.audio.ForegroundRecorder
import java.util.function.BooleanSupplier
import org.llmasr.minimal.audio.RecordingControl
import org.llmasr.minimal.audio.WaveInput
import org.llmasr.minimal.diagnostics.RuntimeLogSource
import org.llmasr.minimal.model.ModelRepository
import org.llmasr.minimal.model.ModelAccess
import org.llmasr.minimal.model.InferenceBackend
import org.llmasr.minimal.platform.OperationContext
import org.llmasr.minimal.task.RequestContext
import org.llmasr.minimal.task.RequestRunner
import org.llmasr.minimal.task.TaskCoordinator
import org.llmasr.minimal.task.TaskKind

/** Named app commands; worker closures retain only application-level ports. */
class AsrOperation @JvmOverloads constructor(private val context: OperationContext?, private val coordinator: TaskCoordinator?,
    private val modelRepository: ModelRepository?, private val appState: AppState?,
    private val textExport: TextExportController<Uri>?, private val inference: InferenceAdapter?,
    private val reports: AppReportWriter?, private val modelAccess: ModelAccess,
    private val transcriptOptions: () -> TranscriptOptions = { TranscriptOptions.OFF }) {
    // Preserve Java null forwarding to this SDK parameter, not a general non-null conversion.
    @Suppress("UNCHECKED_CAST") private fun <T> unchanged(value: Any?): T = value as T
    private val runner = RequestRunner(coordinator, { ResultFiles.cleanTemporary(context!!.filesDir()) },
        AppRequestPolicy(reports, StateImpl()), { ctx ->
            try {
                if (ctx.inputWav != null && ctx.inputWav!!.exists() && !ctx.inputWav!!.delete()) throw IOException("无法删除请求临时WAV")
            } finally {
                val binding = requestModel; requestModel = null; modelAccess.unpin(binding)
            }
        })
    private var requestModel: ModelAccess.Binding? = null
    private val releaseDispatch = java.util.concurrent.atomic.AtomicBoolean()
    init { coordinator!!.addListener { dispatchRelease() } }
    private fun dispatchRelease() {
        if (coordinator!!.isPoisoned() || modelAccess.residentSnapshot()?.pendingRelease != true || coordinator.isBusy() || !releaseDispatch.compareAndSet(false, true)) return
        try {
            val completed = java.util.concurrent.atomic.AtomicBoolean()
            val accepted = runner.submit(TaskKind.MAINTENANCE, { modelAccess.release(); completed.set(true) }, {}, {
                if (completed.get()) releaseDispatch.set(false)
            })
            if (!accepted) releaseDispatch.set(false)
        } catch (failure: RuntimeException) {
            // Do not spin synchronous rejection/reentrant coordinator listeners.
            // Pending stays closed; a later explicit release permits one retry.
        }
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open fun startRelease(): Boolean {
        if (coordinator!!.isPoisoned()) return false
        if (!coordinator.isBusy()) releaseDispatch.set(false)
        modelAccess.requestRelease()
        dispatchRelease()
        return true
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open fun startPrepare(): Boolean = runner.submit(TaskKind.MAINTENANCE, {
        val binding = modelAccess.pin()
        try {
            val load = modelAccess.prepare(modelAccess.configPath(File(modelRepository!!.modelDir(), "config.json").absolutePath), modelAccess.cachePath(context!!.cacheDir()!!.absolutePath))
            appState!!.setLastStatus(String.format(Locale.ROOT, if (modelAccess.executionBackend() == InferenceBackend.OPENCL)
                "OpenCL 模型已驻留 · 加载 %.2fs；App / 输入法共用；CPU 音频，算子可能回退 CPU。" else
                "模型已显式准备 · 加载 %.2fs；App / 输入法共用 CPU 内存实例。", load))
        } finally { modelAccess.unpin(binding) }
    })
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open fun startBackendChange(next: InferenceBackend): Boolean = runner.submit(TaskKind.MAINTENANCE, {
        modelAccess.changeBackend(next)
        appState!!.setLastStatus("推理设置已保存：" + next.id + "；请显式准备。OpenCL 为实验性 CPU 音频 / GPU 主运行时，准备后驻留复用，算子可能回退 CPU。")
    })
    @Volatile private var recording: RecordingControl? = null
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun recording(): RecordingControl? = recording
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun textExport(): TextExportController<Uri>? = textExport
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open fun cancelRecording() { val r = recording; if (r != null) r.cancel() }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open fun startSample(language: String?): Boolean = runner.submit(TaskKind.INFERENCE, { ctx ->
        val options = transcriptOptions()
        requestModel = modelAccess.pin()
        modelAccess.requireResidentReady()
        // Retain the internal stream contract for host fixtures; the phone trial ships no sample.
        val input = try { context!!.openAsset("sample.wav") }
            catch (missing: java.io.FileNotFoundException) { throw IOException("此版本未包含示例音频；请录音或选择 WAV。") }
        var primary: Throwable? = null
        try {
            if (input == null) throw IOException("此版本未包含示例音频；请录音或选择 WAV。")
            transcribeFromStream(ctx, input, language, "public-zh-example", options)
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally {
            if (input != null) {
                if (primary == null) input.close()
                else try { input.close() } catch (secondary: Throwable) {
                    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                    (primary as java.lang.Throwable).addSuppressed(secondary)
                }
            }
        }
    })
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open fun startWave(uri: Uri?, language: String?): Boolean = runner.submit(TaskKind.INFERENCE, { ctx ->
        val options = transcriptOptions()
        requestModel = modelAccess.pin()
        modelAccess.requireResidentReady()
        val cr = context!!.contentResolver()
        val input = cr!!.openInputStream(unchanged<Uri>(uri))
        var primary: Throwable? = null
        try {
            if (input == null) throw IOException("无法读取音频")
            transcribeFromStream(ctx, input, language, "user-selected-wav", options)
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally {
            if (input != null) {
                if (primary == null) input.close()
                else try { input.close() } catch (secondary: Throwable) {
                    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                    (primary as java.lang.Throwable).addSuppressed(secondary)
                }
            }
        }
    })
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open fun startRecording(language: String?): Boolean = startRecording(language) { null }

    fun startRecording(language: String?, selectObserver: () -> WaveInput.Observer?): Boolean {
        val control = RecordingControl()
        var observer: WaveInput.Observer? = null
        return runner.submit(TaskKind.INFERENCE, { ctx ->
            val options = transcriptOptions()
            val wav: ByteArray
            try {
                requestModel = modelAccess.pin()
                modelAccess.requireResidentReady()
                wav = ForegroundRecorder.capture(control) { seconds -> appState!!.setLastStatus(String.format(Locale.ROOT,
                    "正在录音 %.1f / 30.0 秒 · 停止后转写，离开界面会取消", seconds)) }
                val observation = WaveInput.observeRecording(wav, control, observer)
                if (!control.tryCommitInference()) throw CancellationException("已取消录音，音频已丢弃")
                if (observation != null) appState!!.setRecordingObservation(observation)
            } finally { clearRecording(control) }
            transcribeFromStream(ctx, ByteArrayInputStream(wav), language, "user-microphone", options)
        }, {
            observer = selectObserver()
            recording = control
            appState!!.setRecordingObservation(null)
            appState.notifyChange()
        }, { clearRecording(control) })
    }
    @Volatile private var liveControl: RecordingControl? = null
    fun cancelLiveRecording() { liveControl?.cancel() }

    internal fun startLiveRecording(language: String?, permission: BooleanSupplier,
        session: LiveRecordingSession): Boolean {
        val state = appState!!
        val control = RecordingControl()
        return runner.submit(TaskKind.INFERENCE, { ctx ->
            val options = transcriptOptions()
            val result = state.resultState()
            val token = result.beginLive()
            try {
                synchronized(control) {
                    if (control.cancelled() || recording !== control || !permission.asBoolean) {
                        control.cancel()
                        throw CancellationException("已停止实时录音或发布；已追加文本保留")
                    }
                }
                requestModel = modelAccess.pin()
                session.run(ctx, RuntimeLogSource.APP, language, { context!!.filesDir() }, {
                    modelAccess.configPath(File(modelRepository!!.modelDir(), "config.json").absolutePath) to
                        modelAccess.cachePath(context!!.cacheDir()!!.absolutePath)
                }, control, { recording === control && permission.asBoolean }, object : LiveRecordingEvents {
                    override fun capturing(backend: InferenceBackend) {
                        state.setLastStatus("正在实时录音 · CPU 语音检测 / " + (if (backend == InferenceBackend.OPENCL) "OpenCL" else "CPU") +
                            " 驻留转写 · 最长30秒；已完成片段按序追加")
                    }
                    override fun segment(segment: LiveRecordingEvents.Segment, publish: (() -> Boolean) -> Unit) {
                        publish { result.appendLive(token, segment.ordinal, segment.voiceStart, segment.voiceEnd, segment.text) }
                        state.notifyChange()
                    }
                    override fun complete(segments: Int, claim: () -> Unit) {
                        claim()
                        reports!!.writeLiveComplete(ctx, segments)
                        // The recording was committed before IO; only this unedited result token can finish.
                        result.finishLive(token, segments, options)
                        ctx.inferenceReported = true
                        state.setLastStatus("实时录音结束 · 已完成${segments}段；实验模式，未验证识别质量。")
                    }
                }, options.hotwordContext())
            } finally { result.endLive(token) }
        }, {
            liveControl = control
            recording = control
            state.setRecordingObservation(null)
        }, {
            if (liveControl === control) liveControl = null
            clearRecording(control)
        })
    }

    private fun clearRecording(control: RecordingControl) { if (recording === control) { recording = null; appState!!.notifyChange() } }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open fun clearResults(): Boolean = runner.submit(TaskKind.MAINTENANCE, { ctx ->
        appState!!.clearText()
        try {
            val cleared = ResultFiles.clearResults(context!!.filesDir())
            appState.setLastStatus("已清除应用内结果（" + (ctx.cleanedTemporary + cleared) + "个文件），模型未删除。")
        } catch (ioe: IOException) { throw IOException("清除结果失败：" + ioe.message) }
    })
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open fun editResult(expectedRevision: Long, edited: String?): Boolean = runner.submit(TaskKind.MAINTENANCE, {
        if (appState!!.applyEdit(expectedRevision, edited) < 0) throw IOException("结果已变化，请重新打开编辑。")
        appState.setLastStatus("已更新当前文本；编辑仅保留在内存，请导出保存。原始推理报告未改写。")
    })
    fun adoptOrganized(expected: ResultState.Snapshot): Boolean = runner.submit(TaskKind.MAINTENANCE, {
        if (!appState!!.resultState().adoptOrganized(expected)) throw IOException("结果已变化，未采用整理稿。")
        appState.setLastStatus("已采用整理稿；本次原文仍可在内存中恢复。")
    })
    fun restoreOriginal(expected: ResultState.Snapshot): Boolean = runner.submit(TaskKind.MAINTENANCE, {
        if (!appState!!.resultState().restoreOriginal(expected)) throw IOException("结果已变化，未恢复原文。")
        appState.setLastStatus("已恢复本次原文；没有改写报告或外部文件。")
    })
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open fun startupOnce(): Boolean = runner.submit(TaskKind.MAINTENANCE, { ctx ->
        modelAccess.loadBackendSettings()
        val restored = try { modelAccess.restoreFast() } catch (unavailable: IOException) { false }
        appState!!.setLastStatus(ResultFiles.startupStatus(ctx.cleanedTemporary) + if (restored)
            "\n已快速恢复校验证明（未做 SHA）；仍需到模型管理显式准备内存模型。"
            else "\n模型尚未准备，请到模型管理完整校验；已有证明可快速恢复。")
    })
    @Throws(IOException::class)
    private fun transcribeFromStream(ctx: RequestContext, input: InputStream, language: String?, source: String, options: TranscriptOptions) {
        val wav = File(context!!.filesDir(), "input-" + ctx.requestId + ".wav")
        ctx.inputWav = wav
        val seconds = WaveInput.canonicalize(input, wav)
        runInference(ctx, wav, seconds, language, source, options)
    }
    @Throws(IOException::class)
    private fun runInference(ctx: RequestContext, wav: File, seconds: Double, language: String?, source: String, options: TranscriptOptions) {
        appState!!.setLastStatus(if (modelAccess.executionBackend() == InferenceBackend.OPENCL) "使用已驻留 OpenCL 模型转写；CPU 音频编码，算子可能回退 CPU……" else "使用已准备模型转写中（CPU）……")
        val r = inference!!.transcribeContext(RuntimeLogSource.APP, ctx.requestId,
            modelAccess.configPath(File(modelRepository!!.modelDir(), "config.json").absolutePath), wav.absolutePath,
            language, modelAccess.cachePath(context!!.cacheDir()!!.absolutePath), options.hotwordContext())
        reports!!.writeSuccess(ctx, r, wav, seconds, language, source)
        ctx.inferenceReported = true
        appState.setLastText(r.display, options)
        appState.setLastStatus(String.format(Locale.ROOT,
            "完成 · 加载 %.2fs / 推理 %.2fs / RTF %.3f\n%s；未作设备性能验收。", r.loadSeconds, r.inferenceSeconds, r.inferenceSeconds / seconds,
            r.executionReport?.status() ?: "实际主运行时尚未验证"))
    }
    private inner class StateImpl : AppRequestPolicy.State {
        override fun lastText(): String? = appState!!.lastText()
        // The admitted live request appends to the existing App field instead of clearing it.
        override fun setLastText(value: String?) { if (liveControl == null) appState!!.setLastText(value) }
        override fun lastStatus(): String? = appState!!.lastStatus()
        override fun setLastStatus(value: String?) { appState!!.setLastStatus(value) }
    }
}
