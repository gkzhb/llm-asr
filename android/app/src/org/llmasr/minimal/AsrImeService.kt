package org.llmasr.minimal

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.KeyEvent
import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import android.view.inputmethod.InputConnection
import org.llmasr.minimal.ime.ImeHistory
import org.llmasr.minimal.platform.ImeTextEditDraft
import android.app.KeyguardManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import org.llmasr.minimal.ime.ImeHistoryStore
import java.lang.ref.WeakReference
import org.llmasr.minimal.ime.ImeController
import org.llmasr.minimal.ime.ImeFieldPolicy
import org.llmasr.minimal.ime.ImePanelGeometry
import org.llmasr.minimal.ime.ImeSession
import org.llmasr.minimal.model.ModelReadiness
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.llmasr.minimal.task.TaskCoordinator

/** Explicit-action voice keyboard; worker listeners retain only a weak target. */
class AsrImeService : InputMethodService() {
    private val panelGeometry = ImePanelGeometry()
    private var panelWindow: org.llmasr.minimal.platform.ImePanelWindow? = null
    private var panelPreferencesLoaded = false
    private var savedPanel: String? = null
    private fun loadPanelPreferences() {
        if (panelPreferencesLoaded) return
        panelPreferencesLoaded = true
        try {
            savedPanel = getSharedPreferences("ime_panel_ui", Context.MODE_PRIVATE).getString("layout", null)
            panelGeometry.restore(savedPanel)
        } catch (ignored: RuntimeException) { panelGeometry.restore(null) }
    }
    private fun savePanelPreferences() {
        val value = panelGeometry.snapshot()
        if (value == savedPanel) return
        try {
            getSharedPreferences("ime_panel_ui", Context.MODE_PRIVATE).edit().putString("layout", value).apply()
            savedPanel = value
        } catch (ignored: RuntimeException) { /* UI remains usable; storage failure never touches the voice owner. */ }
    }
    private var panelUi: ImePanelUi? = null
    private var graph: AppGraph? = null
    private var controller: ImeController? = null
    private var session: ImeSession? = null
    private var liveRecordingGate: CaptureGate? = null
    private var rerecordFor: ImeSession? = null
    private data class RecoveryTicket(val field: String, val generation: Long)
    private var recovery: RecoveryTicket? = null
    private var inputView: View? = null
    private var inputViewGeneration = 0L
    private var language = 0
    private var editorIdentity = 0L
    private var historyOpen = false
    private var historyEpoch = 0L
    private var historyGeneration = -1L
    private var historyConnection: InputConnection? = null
    private var historyMenu: ImeHistoryMenuUi? = null
    private var historyMessage: String? = null
    private var historyCards = emptyList<ImeHistoryCardUi>()
    private var historyReady = false
    private var historyBodyVersion = 0L
    private var replaceDraftFor: ImeSession? = null
    private var replaceDraftRevision = -1L
    private var draftAdmissionGeneration = 0L
    private var organizedFor: ImeSession? = null
    private var organizedRevision = -1L
    private val historyMain = Handler(Looper.getMainLooper())
    private var visible = false
    private var alive = false
    private var setupError = "初始化失败，请打开主App检查模型。"
    private val refresh = UiRefresh(this)
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open override fun onCreate() {
        super.onCreate(); alive = true; loadPanelPreferences()
        try {
            AppGraph.install(applicationContext); graph = AppGraph.get()
            controller = ImeController(graph!!.coordinator(), graph!!.imeBackend(), refresh::onChange, graph!!.imeHistory())
            graph!!.coordinator()!!.addListener(refresh)
            graph!!.readiness()!!.addListener(refresh)
        } catch (e: Exception) { setupError = "初始化失败，请打开主App检查安装。" }
        catch (e: LinkageError) { setupError = "初始化失败，请打开主App检查安装。" }
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open override fun onEvaluateFullscreenMode(): Boolean = false
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open override fun onCreateInputView(): View {
        loadPanelPreferences()
        releasePanel()
        closeHistory()
        language = 0
        val ui = ImePanelUi(this)
        panelUi = ui
        val platformWindow = window.window
        if (platformWindow != null && panelWindow == null) panelWindow = org.llmasr.minimal.platform.ImePanelWindow(platformWindow, panelGeometry, Runnable { render() }, Runnable { savePanelPreferences() })
        val stage = panelWindow?.attach(ui.view, ui.dragHandle, ui.leftGrip, ui.rightGrip) ?: ui.view
        inputView = stage
        ui.view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                if (alive && panelUi === ui && inputView === stage) render()
            }
            override fun onViewDetachedFromWindow(view: View) {
                if (panelUi === ui && inputView === stage) {
                    inputViewGeneration++
                    closeHistory()
                    ui.clear()
                }
            }
        })
        render()
        return stage
    }
    private fun releasePanel() {
        inputViewGeneration++
        inputView = null
        panelWindow?.detach()
        val old = panelUi
        panelUi = null
        old?.release()
    }
    private fun voiceViewCurrent(generation: Long): Boolean =
        Looper.myLooper() == Looper.getMainLooper() && alive && !historyOpen && inputViewGeneration == generation &&
            inputView?.isAttachedToWindow == true && panelUi?.view?.isShown == true && isInputViewShown

    private fun voiceTools(floating: Boolean, generation: Long): List<ImeKey> {
        val identity = editorIdentity
        fun tool(description: String, icon: ImeIcon, enabled: Boolean = true, action: () -> Unit) =
            ImeKey(description, icon, enabled = enabled) {
                if (enabled && identity == editorIdentity && voiceViewCurrent(generation)) action()
            }
        return listOf(
            tool(if (floating) "停靠输入法" else "悬浮输入法", if (floating) ImeIcon.DOCK else ImeIcon.FLOAT) {
                if (panelWindow?.floating() == floating) panelWindow?.toggle()
            },
            tool("返回上一输入法", ImeIcon.PREVIOUS, action = this::returnToPreviousInputMethod),
            tool("选择输入法", ImeIcon.KEYBOARD) { leaveForExternalUi(this::showKeyboardPicker) },
            tool("查看最近50条文字", ImeIcon.HISTORY, eligible() && controller?.busy() == false && !deviceLocked(), this::toggleHistory),
            tool("输入法设置", ImeIcon.SETTINGS) {
                leaveForExternalUi {
                    startActivity(Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_IME_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                }
            }
        )
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open override fun onConfigureWindow(window: android.view.Window, isFullscreen: Boolean, isCandidatesOnly: Boolean) {
        super.onConfigureWindow(window, isFullscreen, isCandidatesOnly)
        panelWindow?.configure()
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open override fun onComputeInsets(outInsets: InputMethodService.Insets) {
        if (panelWindow?.insets(outInsets, visible && isInputViewShown) != true) super.onComputeInsets(outInsets)
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open override fun onConfigurationChanged(configuration: android.content.res.Configuration) {
        releasePanel()
        visible = false; invalidate()
        super.onConfigurationChanged(configuration)
    }
    private fun leaveForExternalUi(launch: Runnable) {
        val field = currentInputEditorInfo?.let { key(it) }
        visible = false; session = null; liveRecordingGate = null; recovery = null
        if (controller != null) controller!!.leaveForExternalUi({ requestHideSelf(0) }, launch)
        else {
            try { requestHideSelf(0) } catch (ignored: RuntimeException) { /* Best-effort hide; still attempt the user action. */ }
            try { launch.run() } catch (ignored: RuntimeException) {}
        }
        recovery = field?.let { RecoveryTicket(it, inputViewGeneration) }
        render()
    }
    private fun returnToPreviousInputMethod() {
        val field = currentInputEditorInfo?.let { key(it) }
        visible = false; invalidate() // Return invalidates without clearing platform show intent.
        try {
            val accepted = try { switchToPreviousInputMethod() } catch (ignored: RuntimeException) { false }
            if (!accepted) showKeyboardPicker()
        } catch (ignored: RuntimeException) { /* Preserve the external-action boundary, including an unavailable picker hint. */ }
        recovery = field?.let { RecoveryTicket(it, inputViewGeneration) }
        render()
    }
    private fun showKeyboardPicker() {
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager?
            if (imm != null) { imm.showInputMethodPicker(); return }
        } catch (ignored: RuntimeException) { /* Do not expose platform/editor exception details. */ }
        Toast.makeText(this, "暂时无法切换，请使用系统输入法选择入口。", Toast.LENGTH_SHORT).show()
    }
    private fun recoverable(): Boolean {
        val ticket = recovery ?: return false
        val info = currentInputEditorInfo ?: return false
        return alive && controller != null && controller?.busy() == false && isInputViewShown &&
            ticket.generation == inputViewGeneration && ticket.field == key(info) &&
            !ImeFieldPolicy.isSensitive(info.inputType, info.imeOptions)
    }
    private fun restartSession() {
        if (!recoverable()) return
        recovery = null
        visible = true; renewSession(); render() // This explicit tap never records.
    }
    private fun primaryAction(action: ImeController.PrimaryAction, canRecover: Boolean, generation: Long): () -> Unit {
        val expected = session
        val revision = expected?.revision()
        val ticket = recovery
        return tap@{
            if (!voiceViewCurrent(generation) || session !== expected || expected?.revision() != revision) return@tap
            val current = controller?.presentation()
            if (canRecover && recovery === ticket && recoverable() && current?.busy == false) restartSession()
            else if (eligible() && current?.primary == action) when (action) {
                ImeController.PrimaryAction.START -> startRecording()
                ImeController.PrimaryAction.STOP -> { controller?.stop(); render() }
                else -> Unit
            }
        }
    }
    private fun invalidate() {
        editorIdentity++
        recovery = null
        organizedFor = null
        panelWindow?.cancelGesture()
        closeHistory()
        rerecordFor = null
        liveRecordingGate = null
        controller?.invalidate()
        session = null
    }
    private fun renewSession() {
        invalidate()
        val info = currentInputEditorInfo
        if (alive && visible && controller != null && info != null) session = controller!!.begin(info.inputType, info.imeOptions, key(info))
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting); checkDraftEditor(info); renewSession(); render(); handoffLocalEditor(info)
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting); checkDraftEditor(info)
        visible = true; renewSession(); panelWindow?.retryFloating(); render(); handoffLocalEditor(info)
    }
    private fun handoffLocalEditor(info: EditorInfo?) {
        if (info == null || !localEditorCurrent(info)) return
        val connection = localEditorConnection() ?: return
        if (!localEditorCurrent(info)) return
        // Neither the EditorInfo nor its capability can authorize a different actual connection.
        historyMain.post {
            if (!localEditorCurrent(info, connection) || !ImeTextEditDraft.PROCESS.claimKeyboardHandoff(info)) return@post
            try {
                if (switchToPreviousInputMethod()) return@post
            } catch (ignored: RuntimeException) { /* A rejected previous-method request may use the typed fallback. */ }
            if (!localEditorCurrent(info, connection)) return@post
            try {
                val manager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager? ?: return@post
                val others = manager.enabledInputMethodList.filter { it.packageName != packageName }
                    .sortedByDescending { it.serviceInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0 }
                val keyboard = others.firstNotNullOfOrNull { ime ->
                    manager.getEnabledInputMethodSubtypeList(ime, true).firstOrNull {
                        it.mode.equals("keyboard", ignoreCase = true) && !it.isAuxiliary
                    }?.let { ime.id to it }
                }
                if (!localEditorCurrent(info, connection)) return@post
                if (keyboard != null) switchInputMethod(keyboard.first, keyboard.second)
                // No safe typed fallback: leave switching to the system keyboard affordance.
            } catch (ignored: RuntimeException) { /* No automatic picker or stale editor reopen. */ }
        }
    }
    private fun localEditorCurrent(info: EditorInfo): Boolean =
        alive && currentInputEditorInfo === info && ImeTextEditDraft.PROCESS.ownsEditor(info) && !deviceLocked()

    private fun localEditorConnection(): InputConnection? = try { currentInputConnection } catch (ignored: RuntimeException) { null }

    private fun localEditorCurrent(info: EditorInfo, connection: InputConnection): Boolean =
        localEditorCurrent(info) && localEditorConnection() === connection && localEditorCurrent(info)

    private fun checkDraftEditor(info: EditorInfo?) {
        val drafts = ImeTextEditDraft.PROCESS
        // Only a genuine bind, not teardown/repaint of a defocused no-learn modal, establishes a new field.
        if (info != null && ImeFieldPolicy.isSensitive(info.inputType, info.imeOptions) && !drafts.ownsEditor(info)) drafts.clear()
    }

    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open override fun onWindowShown() { super.onWindowShown(); panelWindow?.retryFloating(); render() }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open override fun onFinishInputView(finishingInput: Boolean) { visible = false; invalidate(); render(); super.onFinishInputView(finishingInput) }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open override fun onFinishInput() { visible = false; invalidate(); render(); super.onFinishInput() }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open override fun onWindowHidden() { visible = false; invalidate(); render(); super.onWindowHidden() }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open override fun onUnbindInput() { visible = false; invalidate(); render(); super.onUnbindInput() }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open override fun onDestroy() {
        releasePanel()
        alive = false; visible = false; invalidate()
        if (graph != null) { graph!!.coordinator()!!.removeListener(refresh); graph!!.readiness()!!.removeListener(refresh) }
        panelWindow?.detach(); panelWindow = null
        refresh.detach(); super.onDestroy()
    }
    private fun permitted(): Boolean = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun eligible(): Boolean {
        val info = currentInputEditorInfo
        return alive && visible && session != null && session!!.valid() && info != null && session!!.fieldKey!!.equals(key(info)) && !ImeFieldPolicy.isSensitive(info.inputType, info.imeOptions)
    }
    private fun startRecording() {
        if (!eligible() || !isInputViewShown || !permitted() || graph?.modelAccess() == null ||
            graph?.coordinator()?.isPoisoned() == true || graph?.modelAccess()?.settingsStatus()?.isNotEmpty() == true ||
            controller?.presentation()?.primary != ImeController.PrimaryAction.START) { render(); return }
        ImeTextEditDraft.PROCESS.clear(); replaceDraftFor = null
        closeHistory()
        val expected = session!!
        if (expected.preview().isNotEmpty() && rerecordFor !== expected) {
            rerecordFor = expected; render(); return // Inline confirmation: Service has no Activity dialog token.
        }
        rerecordFor = null
        if (session === expected && eligible() && isInputViewShown && permitted()) {
            val selected = when (language) { 1 -> "English"; 2 -> "auto"; else -> "Chinese" }
            val graph = graph!!
            val livePreview = graph.imeLiveRecordingEnabled()
            val gate = CaptureGate(this, expected, livePreview)
            if (livePreview && !gate.allowed()) { render(); return }
            if (controller!!.start(expected, selected, gate, livePreview) { graph.recordingObserver() }) {
                liveRecordingGate = if (livePreview) gate else null
            }
        }
        render()
    }
    private fun commitPreview() {
        if (Looper.myLooper() != Looper.getMainLooper()) return
        rerecordFor = null
        if (historyOpen || organizedFor != null) return
        val generation = inputViewGeneration
        val expected = session
        val info = currentInputEditorInfo
        val connection = localEditorConnection()
        fun sameEditor() = session === expected && currentInputEditorInfo === info &&
            voiceViewCurrent(generation) && eligible() && liveRecordingGate?.allowed() != false
        fun mayWrite() = sameEditor() && localEditorConnection() === connection && sameEditor() && !deviceLocked()
        if (info == null || !mayWrite()) { invalidate(); render(); return }
        controller!!.commit(expected, key(info), info.inputType, info.imeOptions,
            if (connection == null) null else ImeController.Commit { text ->
                mayWrite() && connection.commitText(text, 1)
            })
        if (session?.preview()?.isEmpty() == true) liveRecordingGate = null
        render()
    }
    /** Manual key admission is separate from voice permission/model/owner readiness. */
    private fun enterAllowed(generation: Long, expected: ImeSession?): Boolean {
        if (!voiceViewCurrent(generation) || !visible || expected == null || session !== expected || !expected.valid()) return false
        val info = currentInputEditorInfo ?: return false
        return expected.fieldKey == key(info) && !ImeFieldPolicy.isSensitive(info.inputType, info.imeOptions)
    }
    private fun insertNewline(generation: Long, expected: ImeSession?) {
        try {
            if (!enterAllowed(generation, expected)) return
            val connection = currentInputConnection ?: return
            if (!enterAllowed(generation, expected)) return
            connection.commitText("\n", 1) // False/throw may already have edited; never retry or consume preview.
        } catch (ignored: RuntimeException) { /* No editor text/exception detail or automatic retry. */ }
    }
    private fun render() {
        val ui = panelUi ?: return
        if (session != null && (!eligible() || !isInputViewShown || liveRecordingGate?.allowed() == false ||
                (!permitted() && controller?.ownsTask() == true))) invalidate()
        val allowed = eligible()
        if (historyOpen && (!allowed || !isInputViewShown || controller?.busy() == true || deviceLocked())) closeHistory()
        recovery?.let { ticket ->
            val info = currentInputEditorInfo
            if (!alive || !isInputViewShown || info == null || key(info) != ticket.field ||
                ticket.generation != inputViewGeneration || ImeFieldPolicy.isSensitive(info.inputType, info.imeOptions)) recovery = null
        }
        val presentation = controller?.presentation(); val busy = presentation?.busy == true
        val wired = graph?.modelAccess() != null
        val state = presentation?.state ?: ImeController.UiState.UNAVAILABLE
        if (!allowed || !permitted() || !isInputViewShown || busy || presentation?.hasPreview != true || rerecordFor !== session) rerecordFor = null
        val confirmRerecord = rerecordFor != null
        val stage = if (confirmRerecord) "丢弃此预览并重录？再次点麦克风确认；点勾保留并输入。" else when (state) {
            ImeController.UiState.PREPARING -> "准备或等待收尾 · 可返回上一键盘 / 收起键盘丢弃"
            ImeController.UiState.RECORDING -> "录音中 · 最长30秒"
            ImeController.UiState.TRANSCRIBING -> if (presentation?.discarded == true) "结果已丢弃，转写继续" else "转写中，完成后预览；返回上一键盘 / 收起键盘可丢弃"
            ImeController.UiState.CANCELLING -> "正在取消，等待收尾"
            ImeController.UiState.ERROR -> "失败，请检查原因后重试"
            ImeController.UiState.OTHER_BUSY -> "应用或上一会话处理中"
            else -> if (presentation?.hasPreview == true) "检查预览后输入" else "点录音开始 · 最长30秒"
        }
        val poisoned = graph?.coordinator()?.isPoisoned() == true
        val settingsUncertain = graph?.modelAccess()?.settingsStatus().orEmpty()
        val status = if (poisoned) graph!!.coordinator()!!.poisonStatus() else if (settingsUncertain.isNotEmpty()) settingsUncertain else if (controller == null) setupError else if (presentation?.ownsTask == true) stage + (if (allowed && presentation.detail.isNotEmpty()) "\n" + presentation.detail else "")
            else if (recoverable()) "旧会话已作废。点「重新开始会话」仅建立空会话，再点录音开始。"
            else if (!allowed) "此输入框不可录音，请切换到普通输入框。"
            else if (!permitted()) "请在App授权麦克风；授权不开始录音。"
            else if (state != ImeController.UiState.ERROR && !wired) "模型管理不可用，请打开App检查安装。"
            else stage + (if (presentation?.detail?.isNotEmpty() == true) "\n" + presentation.detail else "")
        val observation = if (allowed && permitted() && isInputViewShown && !poisoned) session?.recordingObservation() else null
        val primary = presentation?.primary ?: ImeController.PrimaryAction.UNAVAILABLE
        val canRecover = !poisoned && settingsUncertain.isEmpty() && recoverable()
        val canStart = !poisoned && settingsUncertain.isEmpty() && allowed && isInputViewShown && permitted() && !busy && wired
        val generation = inputViewGeneration
        val expected = session
        val revision = expected?.revision()
        if (organizedFor !== expected || revision != organizedRevision ||
            !editAllowed(expected, organizedRevision, generation) || expected?.organized() == null) organizedFor = null
        val draft = organizedFor?.organized()
        val floating = panelWindow?.floating() == true
        val record = recordKey(primary, canRecover, canStart, allowed, confirmRerecord, state, presentation?.hasPreview == true, generation)
        val commit = ImeKey("输入预览文本", ImeIcon.CHECK, "输入", !poisoned && allowed && !busy && draft == null && presentation?.hasPreview == true) {
            if (voiceViewCurrent(generation) && session === expected && expected?.revision() == revision) commitPreview()
        }
        val enter = ImeKey("插入换行", ImeIcon.ENTER, "回车", try { enterAllowed(generation, expected) } catch (ignored: RuntimeException) { false }) {
            insertNewline(generation, expected)
        }
        val identity = editorIdentity
        val voice = ImeVoiceUi(voiceTools(floating, generation),
            if (draft == null) status else "整理稿预览 · 采用后仍需手动输入；原识别历史保留。",
            observation?.let { "语音观察 · ${it.label}（仅诊断）" },
            if (allowed) draft ?: expected!!.preview() else "", editingKeys(), language,
            { selected -> if (identity == editorIdentity && voiceViewCurrent(generation) && controller?.busy() != true && selected in 0..2) { language = selected; render() } },
            !busy, listOf(record, commit, enter), identity)
        ui.publish(voice, historyUi(generation), floating)
    }
    private fun recordKey(primary: ImeController.PrimaryAction, canRecover: Boolean, canStart: Boolean, allowed: Boolean,
                          confirmRerecord: Boolean, state: ImeController.UiState, hasPreview: Boolean, generation: Long): ImeKey {
        val stopping = primary == ImeController.PrimaryAction.STOP
        val waiting = primary == ImeController.PrimaryAction.WAIT
        val label = when {
            canRecover -> "恢复会话"
            stopping -> "停止"
            waiting -> "处理中"
            confirmRerecord -> "确认重录"
            else -> "录音"
        }
        val description = when {
            canRecover -> "重新开始会话"
            stopping -> "停止录音并转写"
            waiting -> "正在处理，请等待；返回上一键盘可丢弃"
            confirmRerecord -> "确认丢弃预览并录音"
            state == ImeController.UiState.ERROR -> "重试录音"
            hasPreview -> "重新录音"
            else -> "开始录音"
        }
        val enabled = canRecover || (allowed && isInputViewShown && stopping) || (primary == ImeController.PrimaryAction.START && canStart)
        return ImeKey(description, if (stopping) ImeIcon.STOP else ImeIcon.MIC, label, enabled, primaryAction(primary, canRecover, generation))
    }
    private fun editAllowed(expected: ImeSession?, revision: Long, generation: Long): Boolean = try {
        Looper.myLooper() == Looper.getMainLooper() && expected != null && session === expected &&
            expected.valid() && expected.revision() == revision && generation == inputViewGeneration &&
            inputView?.isAttachedToWindow == true && eligible() && isInputViewShown && !historyOpen &&
            controller?.busy() == false && graph?.coordinator()?.isPoisoned() != true && permitted() && !deviceLocked()
    } catch (ignored: RuntimeException) { false }
    private fun deviceLocked(): Boolean = try {
        val manager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager?
        manager == null || manager.isDeviceLocked
    } catch (ignored: RuntimeException) { true }
    private fun editingKeys(): List<ImeKey> {
        val admission = ++draftAdmissionGeneration
        val drafts = ImeTextEditDraft.PROCESS
        if (deviceLocked()) drafts.clear()
        val expected = session
        val revision = expected?.revision() ?: -1L
        val generation = inputViewGeneration
        val allowed = editAllowed(expected, revision, generation)
        val pending = drafts.pending()
        fun admitted() = admission == draftAdmissionGeneration && editAllowed(expected, revision, generation)
        if (replaceDraftFor !== expected || replaceDraftRevision != revision || !allowed || !pending) replaceDraftFor = null
        val replacing = replaceDraftFor != null
        val edit = ImeKey("编辑当前语音预览，打开本地文字编辑界面", ImeIcon.CHECK, "编辑", allowed && expected?.preview()?.isNotEmpty() == true) {
            if (admitted() && expected!!.preview().isNotEmpty()) launchEditor(null, expected.preview())
        }
        val candidate = if (allowed) expected?.organized() else null
        if (candidate != null && organizedFor === expected) return listOf(
            ImeKey("退出整理稿预览，保留原文", ImeIcon.CROSS, "保留原文") {
                if (admitted()) { organizedFor = null; render() }
            },
            ImeKey("采用整理稿到预览，不会输入宿主", ImeIcon.CHECK, "采用整理稿") {
                if (admitted() && organizedFor === expected && expected?.organized() == candidate) {
                    organizedFor = null
                    controller?.editPreview(expected, revision, candidate)
                    render()
                }
            }
        )
        val organized = candidate?.let {
            ImeKey("查看本次转写的整理稿", ImeIcon.CHECK, "整理稿") {
                if (admitted() && expected?.organized() == candidate) {
                    organizedFor = expected; organizedRevision = revision; render()
                }
            }
        }
        if (!allowed || !pending) return listOfNotNull(edit, organized)
        val load = ImeKey("将编辑草稿载入当前预览，之后仍需单独输入", ImeIcon.CHECK, if (replacing) "确认替换预览" else "载入草稿") {
            if (admitted() && drafts.pending()) {
                if (expected!!.preview().isNotEmpty() && !replacing) {
                    replaceDraftFor = expected; replaceDraftRevision = revision
                    historyFeedback("当前已有语音预览；再次点确认替换预览才会替换，不会输入宿主。")
                } else {
                    val text = drafts.adopt()
                    if (text != null && editAllowed(expected, revision, generation)) controller?.editPreview(expected, revision, text)
                    replaceDraftFor = null
                }
                render()
            }
        }
        val discard = ImeKey("丢弃尚未接纳的编辑草稿", ImeIcon.CROSS, "丢弃草稿") {
            if (admitted()) { drafts.clear(); replaceDraftFor = null; render() }
        }
        return listOfNotNull(edit, organized, load, discard)
    }
    private fun launchEditor(original: ImeHistory?, text: String) {
        val store = graph?.imeHistory()
        if (original != null && store == null) { historyFeedback("历史暂不可用，未打开编辑。"); return }
        val main = historyMain
        val save = if (original == null) null else ImeTextEditDraft.Save { replacement, result ->
            store!!.update(original, replacement) { snapshot ->
                main.post {
                    val success = snapshot.available && snapshot.failure == org.llmasr.minimal.ime.ImeHistoryStore.Failure.NONE
                    val message = when (snapshot.failure) {
                        org.llmasr.minimal.ime.ImeHistoryStore.Failure.VALIDATION -> "文字为空或超出32768字节，未修改原记录。"
                        org.llmasr.minimal.ime.ImeHistoryStore.Failure.CONFLICT -> "原记录已删除或变化，未覆盖；请重新打开历史。"
                        else -> if (success) "历史已保存；请手动返回并切回语音输入法。" else "历史保存失败，未主动清空原文件；请取消后重试。"
                    }
                    result.complete(success, message)
                }
            }
        }
        draftAdmissionGeneration++
        ImeTextEditDraft.PROCESS.begin(text, original != null, save)
        ImeTextEditDraft.PROCESS.watch(applicationContext)
        visible = false; invalidate()
        try {
            startActivity(Intent(this, ImeTextEditActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
            historyMain.postDelayed({ ImeTextEditDraft.PROCESS.expire() }, ImeTextEditDraft.LIFETIME_MS)
        } catch (ignored: RuntimeException) { ImeTextEditDraft.PROCESS.clear(); historyFeedback("无法打开本地编辑界面；未更改文字。"); }
        render()
    }
    private fun historyUi(generation: Long): ImeHistoryUi? {
        if (!historyOpen) return null
        val expected = session ?: return null
        val revision = expected.revision()
        val epoch = historyEpoch
        val back = ImeKey("返回语音面板", ImeIcon.BACK) {
            if (Looper.myLooper() == Looper.getMainLooper() && alive && inputViewGeneration == generation &&
                historyOpen && historyEpoch == epoch && inputView?.isAttachedToWindow == true) { closeHistory(); render() }
        }
        val clear = ImeKey("删除全部历史记录", ImeIcon.DELETE_ALL, enabled = historyReady && historyCards.isNotEmpty() && historyMenu == null) {
            if (historyReady && historyCards.isNotEmpty() && historyValid(expected, revision, epoch) && historyMenu == null) requestHistory("")
        }
        return ImeHistoryUi(historyBodyVersion, historyMessage, historyCards, back, clear, historyMenu)
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && backFromHistory) return true
        if (keyCode == KeyEvent.KEYCODE_BACK && historyOpen) {
            backFromHistory = true
            if (historyMenu != null) dismissHistoryMenu(true) else { closeHistory(); render() }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && backFromHistory) { backFromHistory = false; return true }
        return super.onKeyUp(keyCode, event)
    }
    private var backFromHistory = false
    private fun closeHistory() {
        historyOpen = false; historyEpoch++
        historyConnection = null; historyGeneration = -1L; historyMenu = null; historySnapshot = null
        historyReady = false; historyCards = emptyList(); historyMessage = null; historyBodyVersion++
    }
    private fun toggleHistory() {
        if (historyOpen) { closeHistory(); render(); return }
        if (!eligible() || !isInputViewShown || controller?.busy() != false || deviceLocked()) return
        val expected = session ?: return
        val revision = expected.revision()
        val generation = inputViewGeneration
        val connection = try { currentInputConnection } catch (ignored: RuntimeException) { null }
        if (session !== expected || revision != expected.revision() || generation != inputViewGeneration ||
            !eligible() || !isInputViewShown || controller?.busy() != false || deviceLocked()) return
        panelWindow?.cancelGesture()
        historyGeneration = generation; historyConnection = connection
        historyOpen = true
        requestHistory(null)
    }
    private fun requestHistory(deleteId: String?) {
        val expected = session ?: return
        val revision = expected.revision()
        if (!historyOpen || !eligible() || !isInputViewShown || controller?.busy() != false || deviceLocked()) {
            closeHistory(); render(); return
        }
        val epoch = ++historyEpoch
        historyMenu = null
        historyReady = false
        // Keep old cards visible but inert while a mutation is in flight.
        historyCards = if (deleteId == null) emptyList() else historyCards.map { it.copy(enabled = false) }
        historyMessage = if (deleteId == null) "正在加载文字历史；等待此前保存完成…" else "正在删除；保存成功前仍保留原记录…"
        render()
        val store = graph?.imeHistory()
        if (store == null) { historyMessage("历史暂不可用；请返回后重试。"); return }
        val weak = WeakReference(this)
        val main = historyMain
        val callback = ImeHistoryStore.Callback { snapshot ->
            main.post {
                val service = weak.get() ?: return@post
                if (!service.historyValid(expected, revision, epoch)) return@post
                service.showHistory(snapshot, expected, revision, epoch)
                if (deleteId != null && snapshot.available) service.historyFeedback("已删除，无法撤销。")
            }
        }
        val accepted = when (deleteId) {
            null -> store.snapshot(callback)
            "" -> store.clear(callback)
            else -> store.delete(deleteId, callback)
        }
        if (!accepted) historyMessage("历史繁忙，未执行操作；请稍后重新打开。")
    }
    private fun historyMessage(message: String) {
        historyCards = emptyList(); historyMessage = message; render()
    }
    private fun historyValid(expected: ImeSession, revision: Long, epoch: Long): Boolean = try {
        Looper.myLooper() == Looper.getMainLooper() && alive && historyOpen && historyEpoch == epoch &&
            historyGeneration == inputViewGeneration && inputView?.isAttachedToWindow == true &&
            session === expected && expected.valid() && expected.revision() == revision &&
            eligible() && isInputViewShown && controller?.busy() == false && !deviceLocked()
    } catch (ignored: RuntimeException) { false }
    private var historySnapshot: ImeHistoryStore.Snapshot? = null
    private fun showHistory(snapshot: ImeHistoryStore.Snapshot, expected: ImeSession, revision: Long, epoch: Long) {
        if (!historyValid(expected, revision, epoch)) return
        historySnapshot = snapshot
        historyReady = snapshot.available
        historyBodyVersion++
        if (!snapshot.available) {
            historyMessage(if (snapshot.failure == ImeHistoryStore.Failure.WRITE)
                "文字历史保存失败；未确认保存的记录可能丢失，原文件未被主动清空。"
                else "文字历史读取失败；已保留原文件，不会覆盖为零条。")
            return
        }
        historyMessage = if (snapshot.records.isEmpty()) "暂无文字历史" else null
        historyCards = snapshot.records.mapIndexed { index, entry ->
            fun admitted() = historyReady && historyMenu == null && historyValid(expected, revision, epoch)
            ImeHistoryCardUi(entry, index + 1, true,
                { if (admitted()) confirmHistory(entry, expected, revision, epoch) },
                { if (admitted()) openHistoryMenu(entry, expected, revision, epoch) },
                { if (admitted()) requestHistory(entry.id) })
        }
        render()
    }
    private fun historyFeedback(message: String) {
        try { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
        catch (ignored: RuntimeException) { /* Feedback never retries a storage or editor operation. */ }
    }
    private fun confirmHistory(entry: ImeHistory, expected: ImeSession, revision: Long, epoch: Long) {
        if (!historyValid(expected, revision, epoch) || historyMenu != null) return
        val original = historyConnection ?: run { historyFeedback("当前输入连接不可用，未输入。请返回后重新打开历史。"); return }
        val connection = try { currentInputConnection } catch (ignored: RuntimeException) { historyFeedback("当前输入连接不可用，未输入。"); return }
        if (!historyValid(expected, revision, epoch)) return
        if (connection !== original) { closeHistory(); render(); historyFeedback("输入连接已变化，未输入；请重新打开历史。"); return }
        // Revoke every retained card/listener BEFORE entering an uncertain host implementation.
        // A record confirmation is independent of the current temporary voice preview.
        val generation = inputViewGeneration
        closeHistory(); render()
        if (session !== expected || !expected.valid() || expected.revision() != revision ||
            generation != inputViewGeneration || !eligible() || !isInputViewShown || controller?.busy() != false || deviceLocked()) return
        val received = try { connection.commitText(entry.originalText, 1) } catch (ignored: RuntimeException) { false }
        historyFeedback(if (received) "已输入此条文字。" else "目标未确认接收，未自动重试；请检查输入框。")
    }
    private fun dismissHistoryMenu(renew: Boolean = false) {
        if (historyMenu == null) return
        historyMenu = null
        if (!renew) return
        val expected = session ?: return
        val revision = expected.revision(); val oldEpoch = historyEpoch
        val snapshot = historySnapshot ?: return
        if (historyValid(expected, revision, oldEpoch)) showHistory(snapshot, expected, revision, ++historyEpoch)
        else { closeHistory(); render() }
    }
    private fun openHistoryMenu(entry: ImeHistory, expected: ImeSession, revision: Long, epoch: Long) {
        if (!historyValid(expected, revision, epoch) || historyMenu != null) return
        fun admitted() = historyMenu?.epoch == epoch && historyMenu?.entryId == entry.id && historyValid(expected, revision, epoch)
        val dismiss = { if (historyMenu?.epoch == epoch && historyMenu?.entryId == entry.id) dismissHistoryMenu(true) }
        historyMenu = ImeHistoryMenuUi(epoch, entry.id, dismiss, listOf(
            "复制" to { if (admitted()) { dismissHistoryMenu(true); copyHistory(entry) } },
            "编辑" to { if (admitted() && !deviceLocked() && permitted()) { dismissHistoryMenu(); launchEditor(entry, entry.originalText) } },
            "删除" to { if (admitted()) { dismissHistoryMenu(); requestHistory(entry.id) } },
            "取消" to dismiss
        ))
        render()
    }
    private fun copyHistory(entry: ImeHistory) {
        try {
            if (deviceLocked()) return
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager?
            if (clipboard == null) { historyFeedback("复制失败，请重试。"); return }
            val clip = ClipData.newPlainText("文字历史", entry.originalText)
            clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
            if (deviceLocked()) return
            clipboard.setPrimaryClip(clip)
            historyFeedback("已复制文字。")
        } catch (ignored: RuntimeException) { historyFeedback("复制失败，请重试。") }
    }
    /** Main-thread snapshot of the actual editor/visibility/permission after slow preparation.
     * Weak target only; a timed-out queued gate can never authorize late capture. */
    private class CaptureGate @JvmOverloads constructor(service: AsrImeService, private val expected: ImeSession,
        private val livePreview: Boolean = false) : ImeController.CaptureIntent {
        private val target = WeakReference(service)
        private val main = Handler(Looper.getMainLooper())
        private val viewGeneration = service.inputViewGeneration
        private val connection = if (livePreview) WeakReference(service.currentInputConnection) else null
        private fun eligibleNow(service: AsrImeService?, requirePermission: Boolean = true): Boolean =
            service != null && service.session === expected && service.eligible() && service.isInputViewShown &&
            (!requirePermission || service.permitted()) &&
            (!livePreview || (service.inputViewGeneration == viewGeneration && service.inputView?.isAttachedToWindow == true &&
                connection?.get()?.let { it === service.currentInputConnection } == true && !service.deviceLocked()))
        override fun start(hardwareStart: Runnable): Boolean = dispatch(hardwareStart, true)
        override fun publishLive(result: Runnable): Boolean = dispatch(result, true)
        private fun dispatch(hardwareStart: Runnable, requirePermission: Boolean): Boolean {
            fun invoke(): Boolean {
                if (!eligibleNow(target.get(), requirePermission)) return false
                hardwareStart.run() // Same main turn as final platform eligibility; no worker/main snapshot gap.
                return true
            }
            if (Looper.myLooper() == Looper.getMainLooper()) return invoke()
            val state = AtomicInteger(0) // queued=0, running=1, abandoned=2, complete=3
            val done = CountDownLatch(1)
            val result = AtomicBoolean(false)
            val failure = AtomicReference<Throwable>()
            val action = Runnable {
                if (!state.compareAndSet(0, 1)) return@Runnable
                try { result.set(invoke()) } catch (caught: Throwable) { failure.set(caught) }
                finally { state.set(3); done.countDown() }
            }
            if (!main.post(action)) return false
            var interrupted = false
            try {
                try {
                    if (!done.await(5, TimeUnit.SECONDS) && state.compareAndSet(0, 2)) return false
                } catch (caught: InterruptedException) {
                    interrupted = true
                    if (state.compareAndSet(0, 2)) return false
                }
                // A running hardware start cannot be abandoned: worker retains AudioRecord
                // and shared owner until its real return, including failure/interrupt paths.
                while (done.count != 0L) {
                    try { done.await() } catch (caught: InterruptedException) { interrupted = true }
                }
                failure.get()?.let { throw it }
                return result.get()
            } finally {
                main.removeCallbacks(action)
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
        // Publish under the same main-thread platform admission as actual start,
        // not on the worker after a stale allowed() snapshot.
        override fun publish(result: Runnable) { dispatch(result, true) }
        override fun allowed(): Boolean {
            val result = AtomicBoolean(false)
            val done = CountDownLatch(1)
            val check = Runnable {
                try {
                    result.set(eligibleNow(target.get()))
                } finally { done.countDown() }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) check.run()
            else {
                if (!main.post(check)) return false
                try { if (!done.await(5, TimeUnit.SECONDS)) return false }
                catch (interrupted: InterruptedException) { Thread.currentThread().interrupt(); return false }
                finally { main.removeCallbacks(check) }
            }
            return result.get()
        }
    }
    private class UiRefresh(service: AsrImeService?) : TaskCoordinator.Listener, ModelReadiness.Listener, Runnable {
        private val target = WeakReference(service)
        private val main = Handler(Looper.getMainLooper())
        override fun onChange() { main.post(this) }
        fun detach() { main.removeCallbacks(this) }
        override fun run() { val service = target.get(); if (service != null && service.alive) service.render() }
    }
    companion object {
        private fun key(info: EditorInfo?): String = if (info == null) "" else java.lang.String.valueOf(info.packageName) + ":" + info.fieldId + ":" + java.lang.String.valueOf(info.fieldName) + ":" + info.inputType + ":" + info.imeOptions
    }
}
