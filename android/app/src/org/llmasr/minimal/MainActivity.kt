package org.llmasr.minimal

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import androidx.activity.ComponentActivity
import org.llmasr.minimal.AppGraph.RecordingChoice
import org.llmasr.minimal.AppGraph.RecordingChoiceState
import org.llmasr.minimal.audio.RecordingControl
import org.llmasr.minimal.asr.TranscriptOptions
import org.llmasr.minimal.platform.ActivityWindow
import org.llmasr.minimal.model.InferenceBackend
import org.llmasr.minimal.modelmanagement.ModelManagementState
import org.llmasr.minimal.modelmanagement.ModelUiText
import org.llmasr.minimal.transcription.AppState
import org.llmasr.minimal.transcription.TextExportController
import org.llmasr.minimal.transcription.TextExportPage
import java.io.IOException
import java.lang.ref.WeakReference

/** Logical routes; asynchronous owners remain in the shared graph. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class MainActivity : ComponentActivity() {
    private enum class Page { HOME, TRANSCRIBE, READ_ALOUD, IME_SETTINGS, INFERENCE_SETTINGS }
    @Volatile private var page = Page.HOME
    private lateinit var screen: AppScreen
    private var language = 0
    private var exportPage: TextExportPage<Uri>? = null
    @Volatile private var foreground = false
    private var pendingEntry: Page? = null
    private var captureDialogGeneration = 0L
    private var captureDialog: AlertDialog? = null
    private var transcriptDialog: AlertDialog? = null
    private var wavePending = 0
    private var waveDeferred: Uri? = null
    private var waveInvalid = false
    private lateinit var graph: AppGraph
    private val appStateListener = ActivityRefresh(this, { it.foreground }, MainActivity::refresh)
    private val readAloudUi = ReadAloudUi(this, { graph }, { foreground && page == Page.READ_ALOUD }, Runnable(appStateListener::onChange))
    private val windowBack = ActivityWindow.BackRegistration(this, ::onBackPressed)

    public override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        screen = AppScreen(this)
        setContentView(screen.view)
        ActivityWindow.configure(this, screen.view)
        try {
            AppGraph.install(applicationContext)
            graph = AppGraph.get()!!
        } catch (_: IOException) {
            val failure = AppScreen.Page("init")
            failure.text("初始化失败，请重新安装完整应用。")
            screen.show(failure)
            return
        }
        restoreUi(state)
        if (state == null && isImeSettingsEntry(intent)) page = Page.IME_SETTINGS
        exportPage = TextExportPage(graph.textExport()!!)
        displayPage()
    }
    private fun restoreUi(state: Bundle?) {
        if (state == null) return
        page = try { Page.valueOf(state.getString("page", "HOME") ?: "HOME") }
        catch (_: IllegalArgumentException) { Page.HOME }
        language = when (state.getString("language")) { "English" -> 1; "auto" -> 2; else -> 0 }
        val high = state.getInt("waveHighWater", WAVE_FIRST - 1)
        synchronized(MainActivity::class.java) {
            if (high < WAVE_FIRST - 1 || high > WAVE_LAST) waveInvalid = true
            else waveHighWater = maxOf(waveHighWater, high)
        }
    }
    private fun homePage(ui: AppScreen.Page) {
        ui.title("离线语音转写")
        var modelName = "未选用"
        for (row in graph.modelManagement().catalogRows()) if (row.selected) modelName = row.deployment.policy.displayName
        ui.text("模型：" + modelName + " · " + ModelUiText.readiness(graph.readiness()!!.state()))
        ui.action("转写", foreground) { requestPage(Page.TRANSCRIBE) }
        ui.action("朗读", foreground) { requestPage(Page.READ_ALOUD) }
        ui.action("模型", foreground, ::openModelManagement)
        ui.secondary("输入法", foreground) { requestPage(Page.IME_SETTINGS) }
        ui.secondary("日志", foreground, ::openLogs)
        ui.secondary("推理设置", foreground) { requestPage(Page.INFERENCE_SETTINGS) }
        ui.disclosure("使用说明", "本应用不联网；模型与推理共享内存实例。CPU 推理需要较多内存，存储空间不是 RAM。静音也会转写，可能产生幻觉。录音后可开启离线语音观察，仅供参考。系统可能在离开后结束进程，不保证后台持续运行。")
    }
    private fun transcriptionPage(ui: AppScreen.Page, busy: Boolean, recording: RecordingControl?,
        exportState: TextExportController.State, state: AppState) {
        ui.title("转写 · 最长30秒")
        val available = foreground && !busy
        ui.text("转写语言")
        ui.choices(arrayOf("中文", "英语", "自动"), language, available) { index ->
            if (canTranscribe()) { language = index; refresh() }
        }
        ui.action("录音", available, ::requestRecording)
        val canStop = foreground && busy && recording != null && !recording.cancelled() && !recording.committed()
        ui.action("停止并转写", canStop && !recording.stopped(), ::stopRecording)
        ui.secondary("丢弃录音", canStop, ::cancelRecording)
        ui.secondary("选文件", available) { if (canTranscribe()) guardCapture(::chooseWave) }
        ui.text(if (graph.coordinator()!!.isPoisoned()) graph.coordinator()!!.poisonStatus() else state.lastStatus())
        ui.selection(state.lastText())
        val value = state.recordingObservation()
        if (value != null) ui.text("最近一次手动停录 · " + value.label + "（不影响转写）")
        ui.secondary("复制", available, ::copyResult)
        ui.secondary("编辑", available) { if (canTranscribe()) editResult() }
        ui.secondary("分享", available) { if (canTranscribe()) guardCapture(::shareText) }
        ui.secondary("导出 TXT", foreground && state.lastText().isNotEmpty() && !exportState.busy()) {
            if (foreground && page == Page.TRANSCRIBE) guardCapture(::beginTextExport)
        }
        ui.text(TextExportController.statusText(exportState))
        ui.text("已开始的外部写入不能撤回；失败可能留下不完整文件。")
        ui.secondary("清除结果…", available, ::confirmClear)
        ui.disclosure("格式与隐私", "WAV：16kHz、单声道、PCM16，0.1–30秒。分享接收方或云存储提供方可能联网同步。TXT 保存当次快照；编辑但未导出的内容不持久化。离开转写页会撤销未提交的文件选择和 TXT 写入。")
    }
    private fun stopRecording() {
        val r = graph.asrOperation()!!.recording()
        if (foreground && page == Page.TRANSCRIBE && r != null) r.stop()
    }
    private fun cancelRecording() {
        val r = graph.asrOperation()!!.recording()
        if (foreground && page == Page.TRANSCRIBE && r != null) { reportCancellation(r.cancel()); refresh() }
    }
    private fun copyResult() {
        if (!canTranscribe()) return
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("ASR", graph.appState()!!.lastText()))
        toast("已复制")
    }
    private fun confirmClear() {
        if (!canTranscribe()) return
        AlertDialog.Builder(this).setTitle("清除应用内结果？")
            .setMessage("清除结果、编辑文本和遗留临时录音，撤销尚未开始的 TXT 写入。已开始的外部写入不能撤回；不删除模型、外部文件或剪贴板。删除不是安全擦除。")
            .setNegativeButton("保留", null).setPositiveButton("清除") { _, _ -> graph.asrOperation()!!.clearResults() }.show()
    }
    private fun imeSettingsPage(ui: AppScreen.Page) {
        ui.title("输入法")
        ui.text("授权不开始录音；启用和选择由您在系统中决定。")
        ui.secondary(if (permitted()) "已授权" else "授权麦克风", foreground) { imeAction {
            if (!permitted()) requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), MIC_PERMISSION)
            else toast("麦克风已授权")
        } }
        ui.secondary("启用输入法", foreground) { imeAction {
            try { startActivity(Intent(android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS)) }
            catch (_: ActivityNotFoundException) { toast("请在系统设置中手动启用语音输入法。") }
        } }
        ui.secondary("切换键盘", foreground) { imeAction {
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager?)?.showInputMethodPicker()
        } }
        recordingChoice(ui, Page.IME_SETTINGS, RecordingChoice.IME_LIVE)
        ui.text("实验模式，默认关闭，与主 App 的开关各自独立。先准备当前模型，再录音，最长30秒。片段只在键盘内预览；结束后仍需手动确认输入。")
        ui.secondary("热词与识别背景 · App / 输入法共用", foreground) { requestPage(Page.INFERENCE_SETTINGS) }
        ui.disclosure("首次使用与隐私", "1. 授权麦克风；2. 在系统设置启用；3. 切换到本输入法后手动录音。敏感输入框不可录音；临时预览需确认才输入。缺少模型时，返回首页→模型。")
    }
    private fun imeAction(action: Runnable) { if (foreground && page == Page.IME_SETTINGS) guardCapture(action) }
    private fun inferenceSettingsPage(ui: AppScreen.Page, busy: Boolean) {
        ui.title("推理设置 · App / 输入法共用")
        ui.title("ASR · 转写设置")
        recordingChoice(ui, Page.INFERENCE_SETTINGS, RecordingChoice.OBSERVATION)
        ui.text("只在普通录音手动停录后离线观察。主 App 和输入法共用；不影响完整录音转写。")
        recordingChoice(ui, Page.INFERENCE_SETTINGS, RecordingChoice.APP_LIVE)
        ui.text("实验模式 · CPU 语音检测，使用已准备的 CPU 或 OpenCL 模型，最长30秒。仅追加到 App 文本；输入法设置独立。")
        transcriptSettings(ui, busy)
        val selection = graph.modelAccess()!!.backendSelection()
        ui.text("当前选择：" + selection.backend.id + (if (selection.persistenceUncertain) "；" + graph.modelAccess()!!.settingsStatus()
            else if (selection.warning) "；设置读取无效，已安全使用 CPU，未改写存储。" else "") +
            "\n" + ModelUiText.residency(graph.modelAccess()!!.residentSnapshot()) + "\n" +
            (if (graph.coordinator()!!.isPoisoned()) graph.coordinator()!!.poisonStatus() else "主运行时证据仅针对当前已准备状态；不代表全部算子 GPU 或加速验收。"))
        ui.choices(arrayOf("CPU（默认，驻留复用）", "GPU · OpenCL（实验性，每次重新加载）"),
            if (selection.persistenceUncertain) -1 else if (selection.backend == InferenceBackend.OPENCL) 1 else 0,
            foreground && !busy) { index -> selectBackend(if (index == 1) InferenceBackend.OPENCL else InferenceBackend.CPU) }
        ui.text("切换会释放原实例，保存确认成功后需重新准备。失败时持久化状态可能不确定，暂停推理；请明确选择并重试保存。OpenCL 仅主解码运行时；音频编码为 CPU，算子可能回退 CPU。驱动可能不可用，未验证速度或质量。完成状态未确认时禁用本进程推理，须完整重启进程。")
    }
    private fun canChangeTranscriptSettings(expected: AppGraph.TranscriptSettingsState): Boolean =
        foreground && page == Page.INFERENCE_SETTINGS && !isFinishing && !isDestroyed &&
            !graph.coordinator()!!.isBusy() && graph.transcriptSettings() === expected

    private fun transcriptSettings(ui: AppScreen.Page, busy: Boolean) {
        val expected = graph.transcriptSettings()
        val options = expected.options
        val enabled = foreground && !busy && transcriptDialog == null
        ui.localToggle("自定义热词", options.hotwordsEnabled, enabled) { target ->
            submitTranscriptSettings(expected, target, options.hotwords, options.backgroundEnabled, options.background)
        }
        ui.secondary("编辑热词", enabled) { editTranscriptSetting(expected, true) }
        ui.text("每行一个人名或术语，最多 32 个。只辅助识别，不保证出现，也不替换转写结果。设置仅在本机保存，下次转写生效。")
        ui.localToggle("识别背景", options.backgroundEnabled, enabled) { target ->
            submitTranscriptSettings(expected, options.hotwordsEnabled, options.hotwords, target, options.background)
        }
        ui.secondary("编辑识别背景", enabled) { editTranscriptSetting(expected, false) }
        ui.text("写一句话说明话题、场景或专有名称，最长 200 个 UTF-16 字符。只在识别时提供背景，不会润色或总结。与启用的热词合计最多 1024 个 UTF-8 字节。")
        ui.text(expected.message)
    }
    private fun submitTranscriptSettings(expected: AppGraph.TranscriptSettingsState, wordsOn: Boolean, words: String,
        backgroundOn: Boolean, background: String): Boolean {
        if (!canChangeTranscriptSettings(expected)) { toast("设置已变化或任务处理中，未保存。"); return false }
        try {
            if (graph.saveTranscriptSettings(expected, TranscriptOptions.parse(wordsOn, words, backgroundOn, background))) return true
            toast("任务处理中，未保存。")
        } catch (invalid: IllegalArgumentException) { toast(invalid.message) }
        return false
    }
    private fun editTranscriptSetting(expected: AppGraph.TranscriptSettingsState, words: Boolean) {
        if (transcriptDialog != null || !canChangeTranscriptSettings(expected)) return
        val options = expected.options
        val field = EditText(this)
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT or (if (words) android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0) or
            android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI)
        field.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS)
        field.setSaveEnabled(false); field.setFreezesText(false); field.setMinLines(if (words) 3 else 1); field.setMaxLines(if (words) 8 else 1)
        field.setFilters(arrayOf(android.text.InputFilter.LengthFilter(if (words) TranscriptOptions.MAX_CONTEXT_BYTES * 2 else TranscriptOptions.MAX_BACKGROUND)))
        field.setHint(if (words) "每行一个热词" else "示例：这是星澜项目的周会，讨论预算和排期。")
        field.setText(if (words) options.hotwords else options.background)
        field.contentDescription = if (words) "热词词表" else "识别背景"
        val dialog = AlertDialog.Builder(this).setTitle(if (words) "编辑本机热词" else "编辑识别背景")
            .setView(field).setNegativeButton("取消", null).setPositiveButton("保存", null).create()
        showTranscriptDialog(dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (transcriptDialog === dialog) {
                val value = field.text.toString()
                if (submitTranscriptSettings(expected, options.hotwordsEnabled, if (words) value else options.hotwords,
                        options.backgroundEnabled, if (words) options.background else value)) dialog.dismiss()
            }
        }
    }
    private fun showTranscriptDialog(dialog: AlertDialog) {
        transcriptDialog = dialog
        dialog.setOnDismissListener { d -> if (transcriptDialog === d) { transcriptDialog = null; if (foreground) refresh() } }
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }
    private fun revokeTranscriptDialog() {
        val previous = transcriptDialog; transcriptDialog = null
        previous?.dismiss()
    }
    private fun canChangeRecordingChoice(owner: Page, state: RecordingChoiceState): Boolean =
        foreground && page == owner && !isFinishing && !isDestroyed && !graph.coordinator()!!.isBusy() && state.pending == null

    private fun recordingChoice(ui: AppScreen.Page, owner: Page, choice: RecordingChoice) {
        val rendered = graph.recordingChoice(choice)
        ui.setting(choice, rendered, canChangeRecordingChoice(owner, rendered), { enabled ->
            val current = graph.recordingChoice(choice)
            if (current === rendered && canChangeRecordingChoice(owner, current) && !graph.saveRecordingChoice(choice, enabled))
                toast("未能提交：" + choice.action(enabled) + "。本次未写入。")
            refresh()
        }, {
            if (canChangeRecordingChoice(owner, rendered) && !graph.retryRecordingChoice(choice, rendered))
                toast("未重试保存；请查看当前设置状态。")
            refresh()
        })
    }
    private fun selectBackend(backend: InferenceBackend) {
        if (!foreground || page != Page.INFERENCE_SETTINGS) return
        if (!graph.asrOperation()!!.startBackendChange(backend)) toast(if (graph.coordinator()!!.isPoisoned()) graph.coordinator()!!.poisonStatus() else "任务处理中，设置未改变。")
        refresh()
    }
    private fun permitted(): Boolean = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
    private fun canTranscribe(): Boolean = foreground && page == Page.TRANSCRIBE && !graph.coordinator()!!.isBusy()
    private fun selectedLanguage(): String = if (language == 1) "English" else if (language == 2) "auto" else "Chinese"
    private fun requestPage(target: Page) { if (foreground && page != target) guardCapture { changePage(target) } }
    private fun changePage(target: Page) {
        if (target == Page.HOME) revokeCaptureDialog()
        if (page == target) return
        revokeTranscriptDialog()
        if (page == Page.READ_ALOUD) readAloudUi.stop()
        if (page == Page.TRANSCRIBE) {
            graph.cancelLiveRecording()
            revokeWave(); exportPage!!.destroy(); exportPage = TextExportPage(graph.textExport()!!)
        }
        page = target; exportPage!!.foreground(foreground && page == Page.TRANSCRIBE); displayPage()
    }
    private fun displayPage() = refresh()
    /** Voluntary navigation guards before leaving; platform pause always cancels capture. */
    private fun guardCapture(action: Runnable) {
        val r = graph.asrOperation()!!.recording()
        if (r == null || r.committed()) { action.run(); return }
        if (r.cancelled()) { graph.appState()!!.setLastStatus("录音已取消，等待收尾。"); action.run(); return }
        revokeCaptureDialog()
        if (captureDialogGeneration == Long.MAX_VALUE) return
        val generation = captureDialogGeneration
        val dialog = AlertDialog.Builder(this).setTitle("结束录音？")
            .setMessage("停止并转写会留在转写页；丢弃后继续此动作。取消需等待麦克风真实释放。")
            .setNegativeButton("继续录音", null)
            .setNeutralButton("停止并转写") { _, _ ->
                if (consumeCaptureDialog(generation, r)) {
                    if (r.committed()) graph.appState()!!.setLastStatus("已开始转写，将继续。") else r.stop()
                    changePage(Page.TRANSCRIBE); refresh()
                }
            }.setPositiveButton("丢弃并继续") { _, _ ->
                if (consumeCaptureDialog(generation, r)) { reportCancellation(r.cancel()); action.run(); refresh() }
            }.create()
        captureDialog = dialog
        dialog.setOnDismissListener { if (generation == captureDialogGeneration) revokeCaptureDialog() }
        try { dialog.show() } catch (_: RuntimeException) { revokeCaptureDialog() }
    }
    private fun consumeCaptureDialog(generation: Long, expected: RecordingControl): Boolean {
        if (generation != captureDialogGeneration || captureDialog == null || !captureDialog!!.isShowing || !foreground || isDestroyed || isFinishing ||
            graph.asrOperation()!!.recording() !== expected || expected.cancelled()) return false
        revokeCaptureDialog()
        return true
    }
    private fun revokeCaptureDialog() {
        if (captureDialogGeneration != Long.MAX_VALUE) captureDialogGeneration++
        val old = captureDialog; captureDialog = null
        if (old != null) try { old.dismiss() } catch (_: RuntimeException) { /* Token already invalid. */ }
    }
    private fun reportCancellation(accepted: Boolean) {
        graph.appState()!!.setLastStatus(if (accepted) "正在取消录音，等待麦克风释放……" else "已开始转写，将继续；本次操作未取消推理。")
    }
    private fun openModelManagement() { if (foreground && (page == Page.HOME || page == Page.READ_ALOUD)) guardCapture { startActivity(Intent(this, ModelManagementActivity::class.java)) } }
    private fun openLogs() { if (foreground && page == Page.HOME) guardCapture { startActivity(Intent(this, LogsActivity::class.java)) } }
    private fun shareText() {
        if (page != Page.TRANSCRIBE || !foreground) return
        if (graph.appState()!!.lastText().isEmpty()) { graph.appState()!!.setLastStatus("暂无文本可分享。"); return }
        val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, graph.appState()!!.lastText())
        try { startActivity(Intent.createChooser(share, "分享当前文本")) }
        catch (_: ActivityNotFoundException) { graph.appState()!!.setLastStatus("没有可接收文本的应用。") }
    }
    private fun beginTextExport() {
        if (page != Page.TRANSCRIBE || !foreground) return
        val ticket = exportPage!!.begin(graph.appState()!!.resultState())
        if (ticket == null) { toast("导出尚未结束、文本为空或超过上限，请重试。"); return }
        val save = Intent(Intent.ACTION_CREATE_DOCUMENT).setType("text/plain").addCategory(Intent.CATEGORY_OPENABLE)
        save.putExtra(Intent.EXTRA_TITLE, "qwen-asr-" + System.currentTimeMillis() + ".txt")
        try { startActivityForResult(save, ticket.requestCode) }
        catch (_: RuntimeException) { exportPage!!.onResult(ticket.requestCode, null); toast("系统没有可用的文件选择器。") }
    }
    private fun chooseWave() {
        if (!canTranscribe() || wavePending != 0 || waveDeferred != null) return
        synchronized(MainActivity::class.java) {
            if (waveInvalid || waveHighWater >= WAVE_LAST) { toast("文件选择次数已达上限，请重启应用。"); return }
            wavePending = ++waveHighWater
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivityForResult(intent, wavePending) }
        catch (_: RuntimeException) { revokeWave(); toast("无法打开文件选择器。") }
    }
    private fun revokeWave() { wavePending = 0; waveDeferred = null }
    private fun consumeWave() {
        if (!foreground || page != Page.TRANSCRIBE) return
        val uri = waveDeferred ?: return
        revokeWave()
        if (!graph.coordinator()!!.isBusy()) graph.asrOperation()!!.startWave(uri, selectedLanguage())
        else toast("任务处理中；未转写，请稍后重新选择。")
    }
    private fun refresh() {
        if (page == Page.READ_ALOUD) {
            val ui = AppScreen.Page(page.name)
            ui.secondary("返回首页", foreground, ::onBackPressed)
            readAloudUi.render(ui, Runnable { requestPage(Page.INFERENCE_SETTINGS) }, Runnable { openModelManagement() })
            screen.show(ui)
            if (foreground && graph.coordinator()!!.isBusy()) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            appStateListener.whileExportBusy(false)
            return
        }
        val s = graph.appState()!!
        val busy = graph.coordinator()!!.isBusy()
        val r = graph.asrOperation()!!.recording()
        val importing = graph.modelManagement().importSnapshot()
        val modelOp = graph.modelManagement().opControl().peekActive()
        val active = if (r != null && !r.committed()) {
            if (r.cancelled()) "录音已取消，等待任务收尾" else if (r.released()) "录音已结束，正在处理" else "录音中 · 最长30秒"
        } else if (modelOp != null) "模型处理中" else if (busy) "任务处理中，任务继续" else ""
        val modelState = graph.modelManagement().state().current()
        val modelNotice = if (modelState.phase == ModelManagementState.Phase.FAILED || modelState.cleanupOutcome == ModelManagementState.Outcome.FAILED)
            "\n模型最近状态：" + ModelUiText.task(modelState) else ""
        val ui = AppScreen.Page(page.name)
        if (page != Page.HOME) ui.secondary("返回首页", foreground, ::onBackPressed)
        ui.text(if (graph.coordinator()!!.isPoisoned()) graph.coordinator()!!.poisonStatus() else if (graph.modelAccess()!!.settingsStatus().isNotEmpty()) graph.modelAccess()!!.settingsStatus()
            else active + (if (importing == null) "" else "\n模型导入：" + ModelUiText.task(importing)) + modelNotice + "\n转写最近状态：" + s.lastStatus())
        val exportState = graph.textExport()!!.state()
        ui.text(if (exportState.phase == TextExportController.Phase.IDLE) "" else "TXT：" + TextExportController.statusText(exportState) +
            "\n已开始的外部写入不能撤回；失败可能留下不完整文件。")
        when (page) {
            Page.HOME -> homePage(ui)
            Page.TRANSCRIBE -> transcriptionPage(ui, busy, r, exportState, s)
            Page.READ_ALOUD -> readAloudUi.render(ui, Runnable { requestPage(Page.INFERENCE_SETTINGS) }, Runnable { openModelManagement() })
            Page.IME_SETTINGS -> imeSettingsPage(ui)
            Page.INFERENCE_SETTINGS -> { inferenceSettingsPage(ui, busy); readAloudUi.settings(ui, foreground && !busy) }
        }
        screen.show(ui)
        if (foreground && busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        appStateListener.whileExportBusy(foreground && exportState.busy())
    }
    private fun requestRecording() {
        if (!canTranscribe()) return
        if (!permitted()) { guardCapture { requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), MIC_PERMISSION) }; return }
        if (!graph.readiness()!!.snapshot().ready()) { graph.appState()!!.setLastStatus("模型未准备，请返回首页→模型，校验或恢复证明。"); return }
        val entry = WeakReference(this)
        graph.startAppRecording(selectedLanguage()) {
            val owner = entry.get()
            owner != null && owner.foreground && owner.page == Page.TRANSCRIBE && owner.permitted()
        }
    }
    override fun onRequestPermissionsResult(request: Int, permissions: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(request, permissions, grants)
        if (request == MIC_PERMISSION && ::graph.isInitialized) {
            val granted = grants.isNotEmpty() && grants[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!granted) graph.cancelLiveRecording()
            graph.appState()!!.setLastStatus(if (granted) "已授权麦克风；请手动点击录音。" else "麦克风未授权；仍可选 WAV，可在系统应用权限中开启。")
        }
    }
    private fun editResult() {
        val original = graph.appState()!!.resultState().begin()
        if (original.isEmpty) { graph.appState()!!.setLastStatus("暂无文本可编辑。"); return }
        val editor = EditText(this)
        editor.setText(original.text); editor.setMinLines(4); editor.setSaveEnabled(false); editor.setFreezesText(false)
        editor.setFilters(arrayOf(android.text.InputFilter.LengthFilter(100000)))
        AlertDialog.Builder(this).setTitle("编辑结果（原始推理报告保留）").setView(editor)
            .setNegativeButton("取消", null).setPositiveButton("应用") { _, _ ->
                graph.asrOperation()!!.editResult(original.revision, editor.text.toString())
            }.show()
    }
    private fun toast(value: String?) { Toast.makeText(this, value, Toast.LENGTH_LONG).show() }
    public override fun onActivityResult(request: Int, code: Int, data: Intent?) {
        super.onActivityResult(request, code, data)
        if (page == Page.TRANSCRIBE && exportPage != null) {
            val target = if (code == RESULT_OK && data != null) data.data else null
            if (exportPage!!.onResult(request, target)) return
        }
        if (request != wavePending || wavePending == 0 || page != Page.TRANSCRIBE) return
        wavePending = 0
        val uri = if (code == RESULT_OK && data != null && data.clipData == null) data.data else null
        if (uri != null && uri.scheme == "content") waveDeferred = uri
        consumeWave()
    }
    public override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); if (::graph.isInitialized) readAloudUi.stop(); revokeCaptureDialog(); revokeTranscriptDialog()
        pendingEntry = if (isImeSettingsEntry(intent)) Page.IME_SETTINGS else Page.HOME
    }
    private fun consumeEntry() {
        val target = pendingEntry; pendingEntry = null
        if (target == null) return
        val r = graph.asrOperation()!!.recording()
        if (r != null && r.cancelled()) graph.appState()!!.setLastStatus("录音已取消，等待收尾。")
        else if (r != null && r.committed()) graph.appState()!!.setLastStatus("已开始转写，将继续。")
        else if (graph.coordinator()!!.isBusy()) graph.appState()!!.setLastStatus("任务继续，等待实际收尾。")
        changePage(target)
    }
    public override fun onSaveInstanceState(out: Bundle) {
        out.putString("page", page.name); out.putString("language", selectedLanguage())
        synchronized(MainActivity::class.java) { out.putInt("waveHighWater", if (waveInvalid) -1 else waveHighWater) }
        super.onSaveInstanceState(out)
    }
    override fun onBackPressed() {
        if (!::graph.isInitialized) { super.onBackPressed(); return }
        guardCapture {
            if (page != Page.HOME) { if (graph.coordinator()!!.isBusy()) toast("任务继续，结果稍后可查看。"); changePage(Page.HOME) }
            else if (graph.coordinator()!!.isBusy() || graph.textExport()!!.state().busy()) AlertDialog.Builder(this).setTitle("离开应用？")
                .setMessage("任务将继续；离开后系统可能结束进程。")
                .setNegativeButton("留在首页", null).setPositiveButton("离开") { _, _ -> super.onBackPressed() }.show()
            else super.onBackPressed()
        }
    }
    public override fun onResume() {
        super.onResume(); windowBack.resumed(); foreground = true
        if (!::graph.isInitialized) return
        graph.appState()!!.addListener(appStateListener); graph.coordinator()!!.addListener(appStateListener)
        graph.readiness()!!.addListener(appStateListener); graph.textExport()!!.addListener(appStateListener)
        graph.modelManagement().state().addListener(appStateListener)
        consumeEntry()
        readAloudUi.resume()
        exportPage!!.foreground(page == Page.TRANSCRIBE); consumeWave(); refresh()
    }
    public override fun onPause() {
        windowBack.paused(); foreground = false; if (::graph.isInitialized) readAloudUi.pause(); revokeCaptureDialog(); revokeTranscriptDialog()
        if (::graph.isInitialized) {
            refresh()
            graph.appState()!!.removeListener(appStateListener); graph.coordinator()!!.removeListener(appStateListener)
            graph.readiness()!!.removeListener(appStateListener); graph.textExport()!!.removeListener(appStateListener)
            graph.modelManagement().state().removeListener(appStateListener)
            exportPage!!.foreground(false); appStateListener.detach(); graph.asrOperation()!!.cancelRecording()
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); super.onPause()
    }
    public override fun onDestroy() {
        if (::graph.isInitialized && foreground) graph.cancelLiveRecording()
        if (::graph.isInitialized) readAloudUi.destroy()
        revokeCaptureDialog(); revokeTranscriptDialog(); revokeWave(); exportPage?.destroy(); appStateListener.detach(); super.onDestroy()
    }
    companion object {
        const val ACTION_IME_SETTINGS = "org.llmasr.minimal.action.IME_SETTINGS"
        private const val MIC_PERMISSION = 12
        private const val WAVE_FIRST = 20
        private const val WAVE_LAST = 99
        private var waveHighWater = WAVE_FIRST - 1
        private fun isImeSettingsEntry(intent: Intent?): Boolean = intent != null && intent.action == ACTION_IME_SETTINGS
    }
}
