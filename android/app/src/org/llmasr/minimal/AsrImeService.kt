package org.llmasr.minimal

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.Gravity
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.View
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import android.view.inputmethod.InputConnection
import org.llmasr.minimal.ime.ImeHistory
import org.llmasr.minimal.platform.ImeTextEditDraft
import android.app.KeyguardManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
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
    private var floatButton: Button? = null
    private var floatingFooter: View? = null
    private var graph: AppGraph? = null
    private var controller: ImeController? = null
    private var session: ImeSession? = null
    private var liveRecordingGate: CaptureGate? = null
    private var rerecordFor: ImeSession? = null
    private var status: TextView? = null
    private var preview: TextView? = null
    private var vadResult: TextView? = null
    private var record: Button? = null
    private data class RecoveryTicket(val field: String, val generation: Long)
    private var recovery: RecoveryTicket? = null
    private var commit: Button? = null
    private var enter: Button? = null
    private var inputView: View? = null
    private var inputViewGeneration = 0L
    private var language: Spinner? = null
    private var historyRoot: View? = null
    private var voiceToolbar: View? = null
    private var historyToolbar: View? = null
    private var historyClear: Button? = null
    private var voiceBody: View? = null
    private var voiceActions: View? = null
    private var historyPanel: LinearLayout? = null
    private var historyScroll: ScrollView? = null
    private var historyButton: Button? = null
    private var historyOpen = false
    private var historyEpoch = 0L
    private var historyGeneration = -1L
    private var historyConnection: InputConnection? = null
    private var historyMenu: PopupWindow? = null
    private var previewEdit: Button? = null
    private var draftLoad: Button? = null
    private var draftDiscard: Button? = null
    private var replaceDraftFor: ImeSession? = null
    private var replaceDraftRevision = -1L
    private var draftAdmissionGeneration = 0L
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
        val ui: Context = ContextThemeWrapper(this, android.R.style.Theme_Material_Light_NoActionBar)
        loadPanelPreferences()
        inputViewGeneration++; inputView = null
        panelWindow?.detach()
        val root = object : LinearLayout(ui) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                if (!historyOpen || panelWindow?.floating() == true) {
                    super.onMeasure(widthSpec, heightSpec); return
                }
                // Measure the CURRENT ordinary voice panel under the CURRENT parent specs. Never
                // use an async/cached layout height, display size, or the number of history rows.
                setHistoryChildrenVisible(false)
                val ordinaryHeight = try {
                    super.onMeasure(widthSpec, heightSpec)
                    measuredHeight
                } finally {
                    setHistoryChildrenVisible(true)
                }
                super.onMeasure(widthSpec, View.MeasureSpec.makeMeasureSpec(ordinaryHeight, View.MeasureSpec.EXACTLY))
            }
        }; root.setOrientation(LinearLayout.VERTICAL)
        historyRoot = root
        val tools = LinearLayout(ui); tools.layoutDirection = View.LAYOUT_DIRECTION_LTR; voiceToolbar = tools
        root.addView(tools, LinearLayout.LayoutParams(-1, dp(ImePanelGeometry.HEADER_DP)))
        buildToolbar(tools)
        val body = LinearLayout(ui); body.orientation = LinearLayout.VERTICAL
        val bodyScroll = ScrollView(ui); bodyScroll.isFillViewport = true; bodyScroll.addView(body)
        voiceBody = bodyScroll
        root.addView(bodyScroll, LinearLayout.LayoutParams(-1, -2, 1f))
        root.setBackgroundColor(Color.rgb(245, 247, 250))
        val pad = dp(8); body.setPadding(pad, pad, pad, pad)
        status = TextView(ui).apply {
            setTextSize(14f); setTextColor(Color.rgb(55, 65, 81)); setPadding(pad, pad, pad, pad)
        }
        body.addView(status)
        vadResult = TextView(ui).apply { setTextSize(14f); visibility = View.GONE }
        body.addView(vadResult)
        preview = TextView(ui); preview!!.setTextSize(18f); preview!!.setTextColor(Color.rgb(17, 24, 39))
        preview!!.setPadding(pad, pad, pad, pad)
        val scroll = ScrollView(ui); scroll.setBackgroundColor(Color.WHITE); scroll.addView(preview)
        body.addView(scroll, LinearLayout.LayoutParams(-1, (72 * resources.displayMetrics.density).toInt()))
        val editRow = LinearLayout(ui); body.addView(editRow)
        previewEdit = button(editRow, "编辑", "编辑当前语音预览，打开本地文字编辑界面", Icon.CHECK) {}
        draftLoad = button(editRow, "载入草稿", "将编辑草稿载入当前预览，之后仍需单独输入", Icon.CHECK) {}
        draftDiscard = button(editRow, "丢弃草稿", "丢弃尚未接纳的编辑草稿", Icon.CROSS) {}
        language = Spinner(ui)
        language!!.setAdapter(ArrayAdapter<String>(ui, android.R.layout.simple_spinner_dropdown_item, arrayOf("中文", "英语", "自动")))
        body.addView(language)
        val row = LinearLayout(ui); root.addView(row, LinearLayout.LayoutParams(-1, dp(ImePanelGeometry.PRIMARY_DP)))
        voiceActions = row
        language!!.setMinimumHeight(dp(48)); language!!.contentDescription = "转写语言"; language!!.tooltipText = "转写语言"
        record = button(row, "录音", "开始录音", Icon.MIC) {}
        commit = button(row, "输入", "输入预览文本", Icon.CHECK, this::commitPreview)
        enter = button(row, "回车", "插入换行", Icon.ENTER) {}
        buildHistoryToolbar(root)
        historyPanel = LinearLayout(ui); historyPanel!!.setOrientation(LinearLayout.VERTICAL)
        historyScroll = ScrollView(ui); historyScroll!!.isFillViewport = true; historyScroll!!.addView(historyPanel)
        historyPanel!!.setPadding(pad, pad, pad, pad)
        root.addView(historyScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        closeHistory()
        val footer = LinearLayout(ui); footer.layoutDirection = View.LAYOUT_DIRECTION_LTR
        footer.visibility = View.GONE
        floatingFooter = footer
        root.addView(footer, LinearLayout.LayoutParams(-1, dp(ImePanelGeometry.FOOTER_DP)))
        val dragHandle = grip(ui, "拖动悬浮输入法，可使用无障碍移动操作", Icon.GRIP)
        val leftGrip = grip(ui, "从左下角调整悬浮输入法大小", Icon.RESIZE_LEFT)
        val rightGrip = grip(ui, "从右下角调整悬浮输入法大小", Icon.RESIZE_RIGHT)
        footer.addView(leftGrip, LinearLayout.LayoutParams(dp(48), -1))
        footer.addView(dragHandle, LinearLayout.LayoutParams(0, -1, 1f))
        footer.addView(rightGrip, LinearLayout.LayoutParams(dp(48), -1))
        val platformWindow = window.window
        if (platformWindow != null && panelWindow == null) panelWindow = org.llmasr.minimal.platform.ImePanelWindow(platformWindow, panelGeometry, Runnable { render() }, Runnable { savePanelPreferences() })
        val stage = panelWindow?.attach(root, dragHandle, leftGrip, rightGrip) ?: root
        inputView = stage
        enter!!.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                // ViewGroup attaches itself before children; bind only once this current key is attached.
                if (alive && inputView === stage && enter === view) bindEnter()
            }
            override fun onViewDetachedFromWindow(view: View) { /* Stage detach advances the click generation. */ }
        })
        stage.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                if (alive && inputView === view) render()
            }
            override fun onViewDetachedFromWindow(view: View) {
                if (inputView === view) { inputViewGeneration++; enter?.isEnabled = false }
            }
        })
        render(); return stage
    }
    private fun buildToolbar(tools: LinearLayout) {
        floatButton = button(tools, "", "悬浮输入法", Icon.FLOAT) {}.apply {
            setOnClickListener { view ->
                if (alive && view === floatButton && inputView?.isAttachedToWindow == true && isInputViewShown) panelWindow?.toggle()
            }
        }
        button(tools, "", "返回上一输入法", Icon.PREVIOUS, this::returnToPreviousInputMethod)
        button(tools, "", "选择输入法", Icon.KEYBOARD) { leaveForExternalUi(this::showKeyboardPicker) }
        historyButton = button(tools, "", "查看最近50条文字", Icon.HISTORY) {
            if (voiceToolbar === tools && !historyOpen) toggleHistory()
        }
        button(tools, "", "输入法设置", Icon.SETTINGS) {
            leaveForExternalUi {
                startActivity(Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_IME_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            }
        }
    }
    private fun buildHistoryToolbar(root: LinearLayout) {
        val bar = LinearLayout(root.context).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
        }
        historyToolbar = bar
        root.addView(bar, LinearLayout.LayoutParams(-1, dp(ImePanelGeometry.HEADER_DP)))
        val back = actionButton(bar.context, "", "返回语音面板", Icon.BACK)
        back.setOnClickListener {
            if (historyOpen && historyToolbar === bar) { closeHistory(); render() }
        }
        bar.addView(back, LinearLayout.LayoutParams(dp(48), dp(48)))
        val title = TextView(bar.context).apply {
            text = "历史记录"
            setTextSize(18f); setTextColor(Color.rgb(17, 24, 39))
            setPadding(dp(8), 0, dp(8), 0)
            isAccessibilityHeading = true
        }
        bar.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        val circle = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.rgb(230, 235, 243))
        }
        val clear = actionButton(bar.context, "", "删除全部历史记录", Icon.DELETE_ALL).apply {
            background = RippleDrawable(ColorStateList.valueOf(Color.rgb(191, 202, 219)), circle, null)
            isEnabled = false
        }
        historyClear = clear
        bar.addView(clear, LinearLayout.LayoutParams(dp(48), dp(48)))
    }
    private fun grip(context: Context, description: String, icon: Icon): View = View(context).apply {
        contentDescription = description; tooltipText = description; isFocusable = true
        setMinimumWidth(dp(48)); setMinimumHeight(dp(48))
        background = ActionIcon(icon)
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
        inputViewGeneration++; inputView = null
        visible = false; invalidate(); panelWindow?.detach()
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
    private fun bindPrimary(action: ImeController.PrimaryAction, canRecover: Boolean) {
        val view = record ?: return
        val generation = inputViewGeneration
        val expected = session
        val revision = expected?.revision()
        val ticket = recovery
        view.setOnClickListener {
            if (historyOpen || !alive || inputViewGeneration != generation || session !== expected ||
                inputView?.isAttachedToWindow != true || !view.isAttachedToWindow || !isInputViewShown) return@setOnClickListener
            val current = controller?.presentation()
            if (expected?.revision() != revision || session !== expected) return@setOnClickListener
            if (canRecover && recovery === ticket && recoverable() && current?.busy == false) restartSession()
            else if (eligible() && current?.primary == action) when (action) {
                ImeController.PrimaryAction.START -> startRecording()
                ImeController.PrimaryAction.STOP -> { controller?.stop(); render() }
                else -> Unit
            }
        }
    }
    private fun setIcon(button: Button, icon: Icon) {
        val drawable = ActionIcon(icon); drawable.setBounds(0, 0, dp(24), dp(24))
        button.setCompoundDrawables(null, drawable, null, null)
    }
    private fun dp(n: Int): Int = (n * resources.displayMetrics.density + 0.5f).toInt()
    private fun semantics(button: Button, description: String) { button.contentDescription = description; button.tooltipText = description }
    private fun actionButton(context: Context, label: String, description: String, icon: Icon? = null): Button {
        val b = Button(context); b.setText(label); b.setAllCaps(false); b.setTextSize(12f)
        b.setMinWidth(dp(48)); b.setMinimumWidth(dp(48)); b.setMinHeight(dp(48)); b.setMinimumHeight(dp(48))
        semantics(b, description)
        if (icon != null) setIcon(b, icon)
        if (label.isEmpty()) b.setPadding(0, 0, 0, 0)
        return b
    }
    private fun button(row: LinearLayout, label: String, description: String, icon: Icon?, action: Runnable): Button {
        val b = actionButton(row.context, label, description, icon)
        b.setOnClickListener { action.run() }
        row.addView(b, LinearLayout.LayoutParams(0, if (label.isEmpty()) -1 else -2, 1f)); return b
    }
    private enum class Icon { MIC, STOP, CROSS, CHECK, SETTINGS, PREVIOUS, KEYBOARD, HISTORY, FLOAT, DOCK, ENTER, BACK, DELETE_ALL, GRIP, RESIZE_LEFT, RESIZE_RIGHT }
    /** Font-independent 24dp symbols; normal Button background retains pressed/disabled feedback. */
    private class ActionIcon(private val icon: Icon) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(31, 41, 55); strokeWidth = 2f; style = Paint.Style.STROKE }
        override fun draw(canvas: Canvas) {
            val checkpoint = canvas.save()
            try {
                canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
                if (icon == Icon.GRIP || icon == Icon.RESIZE_LEFT || icon == Icon.RESIZE_RIGHT) {
                    drawGrip(canvas)
                    return
                }
                canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
                when (icon) {
                    Icon.MIC -> { canvas.drawRoundRect(9f, 2f, 15f, 15f, 3f, 3f, paint); canvas.drawArc(6f, 7f, 18f, 19f, 0f, 180f, false, paint); canvas.drawLine(12f, 19f, 12f, 22f, paint); canvas.drawLine(8f, 22f, 16f, 22f, paint) }
                    Icon.HISTORY -> { canvas.drawArc(3f, 3f, 21f, 21f, 0f, 360f, false, paint); path(canvas, floatArrayOf(12f, 5f, 12f, 12f, 17f, 15f)) }
                    Icon.FLOAT -> { canvas.drawRect(2f, 3f, 22f, 21f, paint); canvas.drawRect(7f, 10f, 19f, 18f, paint) }
                    Icon.ENTER -> path(canvas, floatArrayOf(20f, 5f, 20f, 14f, 4f, 14f, 9f, 9f, 4f, 14f, 9f, 19f))
                    Icon.STOP -> canvas.drawRect(5f, 5f, 19f, 19f, paint)
                    Icon.CROSS -> { canvas.drawLine(5f, 5f, 19f, 19f, paint); canvas.drawLine(19f, 5f, 5f, 19f, paint) }
                    Icon.CHECK -> path(canvas, floatArrayOf(3f, 12f, 9f, 18f, 21f, 5f))
                    Icon.BACK -> path(canvas, floatArrayOf(11f, 5f, 4f, 12f, 11f, 19f, 4f, 12f, 21f, 12f))
                    Icon.DELETE_ALL -> {
                        canvas.drawLine(4f, 6f, 20f, 6f, paint)
                        canvas.drawLine(9f, 3f, 15f, 3f, paint)
                        path(canvas, floatArrayOf(6f, 6f, 7f, 21f, 17f, 21f, 18f, 6f))
                        canvas.drawLine(10f, 9f, 10f, 17f, paint); canvas.drawLine(14f, 9f, 14f, 17f, paint)
                    }
                    Icon.DOCK -> { canvas.drawRect(2f, 8f, 22f, 21f, paint); canvas.drawLine(3f, 16f, 21f, 16f, paint) }
                    Icon.SETTINGS -> {
                        canvas.drawArc(5f, 5f, 19f, 19f, 0f, 360f, false, paint)
                        canvas.drawArc(9f, 9f, 15f, 15f, 0f, 360f, false, paint)
                        canvas.drawLine(12f, 2f, 12f, 5f, paint); canvas.drawLine(12f, 19f, 12f, 22f, paint)
                        canvas.drawLine(2f, 12f, 5f, 12f, paint); canvas.drawLine(19f, 12f, 22f, 12f, paint)
                    }
                    Icon.GRIP, Icon.RESIZE_LEFT, Icon.RESIZE_RIGHT -> Unit
                    Icon.KEYBOARD, Icon.PREVIOUS -> {
                        canvas.drawRect(2f, 5f, 22f, 19f, paint)
                        if (icon == Icon.PREVIOUS) { path(canvas, floatArrayOf(11f, 8f, 7f, 12f, 11f, 16f)); canvas.drawLine(7f, 12f, 18f, 12f, paint) }
                        else { for (x in 5..19 step 4) { canvas.drawPoint(x.toFloat(), 9f, paint); canvas.drawPoint(x.toFloat(), 13f, paint) }; canvas.drawLine(7f, 16f, 17f, 16f, paint) }
                    }
                }
            } finally { canvas.restoreToCount(checkpoint) }
        }
        private fun drawGrip(canvas: Canvas) {
            val cx = bounds.width() / 2f
            val cy = bounds.height() / 2f
            val unit = bounds.height() / 48f
            canvas.translate(cx, cy); canvas.scale(unit, unit)
            if (icon == Icon.GRIP) {
                canvas.drawRoundRect(-19f, -1f, 19f, 1f, 1f, 1f, paint)
            } else {
                val side = if (icon == Icon.RESIZE_LEFT) -1 else 1
                canvas.drawLine(-6f * side, 6f, 6f * side, -6f, paint)
                canvas.drawLine(0f, 6f, 6f * side, 0f, paint)
            }
        }
        private fun path(canvas: Canvas, points: FloatArray) {
            val path = Path(); path.moveTo(points[0], points[1]); for (i in 2 until points.size step 2) path.lineTo(points[i], points[i + 1]); canvas.drawPath(path, paint)
        }
        override fun isStateful(): Boolean = true
        override fun onStateChange(state: IntArray): Boolean {
            paint.color = if (state.contains(android.R.attr.state_enabled)) Color.rgb(31, 41, 55) else Color.rgb(140, 145, 153)
            invalidateSelf(); return true
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
        @Suppress("OVERRIDE_DEPRECATION") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
    private fun invalidate() { recovery = null; panelWindow?.cancelGesture(); closeHistory(); rerecordFor = null; liveRecordingGate = null; if (controller != null) controller!!.invalidate(); session = null }
    private fun renewSession() {
        invalidate()
        val info = currentInputEditorInfo
        if (alive && visible && controller != null && info != null) session = controller!!.begin(info.inputType, info.imeOptions, key(info))
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting); renewSession(); render(); handoffLocalEditor(info)
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting); visible = true; renewSession(); panelWindow?.retryFloating(); render(); handoffLocalEditor(info)
    }
    private fun handoffLocalEditor(info: EditorInfo?) {
        if (!alive || info == null || !ImeTextEditDraft.PROCESS.ownsEditor(info)) return
        // Defer until the framework finishes binding; a newer editor invalidates the capability.
        historyMain.post {
            if (!alive || currentInputEditorInfo !== info || !ImeTextEditDraft.PROCESS.ownsEditor(info) || deviceLocked()) return@post
            try {
                val manager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager? ?: return@post
                val keyboard = manager.enabledInputMethodList.asSequence()
                    .filter { it.packageName != packageName }
                    .sortedByDescending { it.serviceInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0 }
                    .mapNotNull { ime ->
                        manager.getEnabledInputMethodSubtypeList(ime, true).firstOrNull {
                            it.mode.equals("keyboard", ignoreCase = true) && !it.isAuxiliary
                        }?.let { ime.id to it }
                    }
                    .firstOrNull() ?: return@post // The modal keeps a system picker as a fallback.
                if (!alive || currentInputEditorInfo !== info || deviceLocked() || !ImeTextEditDraft.PROCESS.claimKeyboardHandoff(info)) return@post
                switchInputMethod(keyboard.first, keyboard.second)
            } catch (ignored: RuntimeException) { /* OEM policy may reject switching; keep the picker. */ }
        }
    }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open override fun onWindowShown() { super.onWindowShown(); panelWindow?.retryFloating(); render() }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open override fun onFinishInputView(finishingInput: Boolean) { visible = false; invalidate(); render(); super.onFinishInputView(finishingInput) }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open override fun onFinishInput() { visible = false; invalidate(); render(); super.onFinishInput() }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open override fun onWindowHidden() { visible = false; invalidate(); render(); super.onWindowHidden() }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS") open override fun onUnbindInput() { visible = false; invalidate(); render(); super.onUnbindInput() }
    @Suppress("NON_FINAL_MEMBER_IN_FINAL_CLASS")
    open override fun onDestroy() {
        inputViewGeneration++; inputView = null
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
            val selected = when (language!!.selectedItemPosition) { 1 -> "English"; 2 -> "auto"; else -> "Chinese" }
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
        if (historyOpen) return
        if (!eligible() || !isInputViewShown || liveRecordingGate?.allowed() == false) {
            invalidate(); render(); return
        }
        val info = currentInputEditorInfo
        val connection = currentInputConnection
        controller!!.commit(session, key(info), info!!.inputType, info.imeOptions,
            if (connection == null) null else ImeController.Commit { text ->
                if (liveRecordingGate?.allowed() == false) false else connection.commitText(text, 1)
            })
        if (session?.preview()?.isEmpty() == true) liveRecordingGate = null
        render()
    }
    /** Manual key admission is separate from voice permission/model/owner readiness. */
    private fun enterAllowed(view: View, generation: Long, expected: ImeSession?): Boolean {
        if (historyOpen || Looper.myLooper() != Looper.getMainLooper() || !alive || !visible || !isInputViewShown ||
            inputViewGeneration != generation || inputView?.isAttachedToWindow != true ||
            !view.isAttachedToWindow || expected == null || session !== expected || !expected.valid()) return false
        val info = currentInputEditorInfo ?: return false
        return expected.fieldKey == key(info) && !ImeFieldPolicy.isSensitive(info.inputType, info.imeOptions)
    }
    private fun insertNewline(view: View, generation: Long, expected: ImeSession?) {
        try {
            if (!enterAllowed(view, generation, expected)) return
            val connection = currentInputConnection ?: return
            if (!enterAllowed(view, generation, expected)) return
            connection.commitText("\n", 1) // False/throw may already have edited; never retry or consume preview.
        } catch (ignored: RuntimeException) { /* No editor text/exception detail or automatic retry. */ }
    }
    private fun bindEnter() {
        val view = enter ?: return
        val generation = inputViewGeneration
        val expected = session
        view.setOnClickListener { insertNewline(view, generation, expected) }
        view.isEnabled = try { enterAllowed(view, generation, expected) } catch (ignored: RuntimeException) { false }
    }
    private fun render() {
        if (status == null) return
        renderPanelMode()
        if (session != null && (!eligible() || !isInputViewShown || liveRecordingGate?.allowed() == false ||
                (!permitted() && controller?.ownsTask() == true))) invalidate()
        bindEnter()
        val allowed = eligible()
        if (!allowed || !isInputViewShown || controller?.busy() == true || deviceLocked()) closeHistory()
        historyButton?.isEnabled = allowed && isInputViewShown && controller?.busy() == false && !deviceLocked()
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
        status!!.setText(if (poisoned) graph!!.coordinator()!!.poisonStatus() else if (settingsUncertain.isNotEmpty()) settingsUncertain else if (controller == null) setupError else if (presentation?.ownsTask == true) stage + (if (allowed && presentation.detail.isNotEmpty()) "\n" + presentation.detail else "")
            else if (recoverable()) "旧会话已作废。点「重新开始会话」仅建立空会话，再点录音开始。"
            else if (!allowed) "此输入框不可录音，请切换到普通输入框。"
            else if (!permitted()) "请在App授权麦克风；授权不开始录音。"
            else if (state != ImeController.UiState.ERROR && !wired) "模型管理不可用，请打开App检查安装。"
            else stage + (if (presentation?.detail?.isNotEmpty() == true) "\n" + presentation.detail else ""))
        preview!!.setText(if (allowed) session!!.preview() else "")
        val observation = if (allowed && permitted() && isInputViewShown && !poisoned) session?.recordingObservation() else null
        vadResult?.apply {
            text = if (observation == null) "" else "语音观察 · ${observation.label}（仅诊断）"
            visibility = if (observation == null) View.GONE else View.VISIBLE
        }
        val primary = presentation?.primary ?: ImeController.PrimaryAction.UNAVAILABLE
        val canRecover = !poisoned && settingsUncertain.isEmpty() && recoverable()
        val canStart = !poisoned && settingsUncertain.isEmpty() && allowed && isInputViewShown && permitted() && !busy && wired
        record!!.setEnabled(canRecover || (allowed && isInputViewShown && primary == ImeController.PrimaryAction.STOP) ||
            (primary == ImeController.PrimaryAction.START && canStart))
        renderRecordIcon(primary == ImeController.PrimaryAction.STOP, canRecover, primary == ImeController.PrimaryAction.WAIT, confirmRerecord)
        bindPrimary(primary, canRecover)
        commit!!.setEnabled(!poisoned && allowed && !busy && presentation?.hasPreview == true)
        semantics(record!!, when {
            canRecover -> "重新开始会话"
            primary == ImeController.PrimaryAction.STOP -> "停止录音并转写"
            primary == ImeController.PrimaryAction.WAIT -> "正在处理，请等待；返回上一键盘可丢弃"
            confirmRerecord -> "确认丢弃预览并录音"
            state == ImeController.UiState.ERROR -> "重试录音"
            presentation?.hasPreview == true -> "重新录音"
            else -> "开始录音"
        })
        language!!.setEnabled(!busy)
        renderEditing()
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
    private fun renderEditing() {
        val admission = ++draftAdmissionGeneration
        val replacing = replaceDraftFor === session && replaceDraftRevision == session?.revision()
        val drafts = ImeTextEditDraft.PROCESS
        val info = try { currentInputEditorInfo } catch (ignored: RuntimeException) { null }
        if (deviceLocked() || (info != null && ImeFieldPolicy.isSensitive(info.inputType, info.imeOptions) && !drafts.ownsEditor(info))) drafts.clear()
        val expected = session
        val revision = expected?.revision() ?: -1L
        val generation = inputViewGeneration
        val allowed = editAllowed(expected, revision, generation)
        val pending = drafts.pending()
        previewEdit?.isEnabled = allowed && expected?.preview()?.isNotEmpty() == true
        draftLoad?.visibility = if (allowed && pending) View.VISIBLE else View.GONE
        draftDiscard?.visibility = if (allowed && pending) View.VISIBLE else View.GONE
        draftLoad?.isEnabled = allowed && pending
        draftDiscard?.isEnabled = allowed && pending
        if (replaceDraftFor !== expected || replaceDraftRevision != revision || !allowed || !pending) replaceDraftFor = null
        draftLoad?.text = if (replaceDraftFor === expected && expected != null) "确认替换预览" else "载入草稿"
        previewEdit?.setOnClickListener {
            if (admission == draftAdmissionGeneration && editAllowed(expected, revision, generation) && expected!!.preview().isNotEmpty()) launchEditor(null, expected.preview())
        }
        draftDiscard?.setOnClickListener {
            if (admission == draftAdmissionGeneration && editAllowed(expected, revision, generation)) { drafts.clear(); replaceDraftFor = null; render() }
        }
        draftLoad?.setOnClickListener {
            if (admission == draftAdmissionGeneration && editAllowed(expected, revision, generation) && drafts.pending()) {
                if (expected!!.preview().isNotEmpty() && !replacing) {
                    replaceDraftFor = expected; replaceDraftRevision = revision
                    historyFeedback("当前已有语音预览；再次点确认替换预览才会替换，不会输入宿主。"); render()
                } else {
                    val text = drafts.adopt()
                    if (text != null && editAllowed(expected, revision, generation)) controller?.editPreview(expected, revision, text)
                    replaceDraftFor = null; render()
                }
            }
        }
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
    private fun renderRecordIcon(stopping: Boolean, canRecover: Boolean, waiting: Boolean, confirmRerecord: Boolean) {
        val b = record ?: return
        val label = when {
            canRecover -> "恢复会话"
            stopping -> "停止"
            waiting -> "处理中"
            confirmRerecord -> "确认重录"
            else -> "录音"
        }
        if (b.text != label) { b.text = label; setIcon(b, if (stopping) Icon.STOP else Icon.MIC) }
    }
    private fun renderPanelMode() {
        val floating = panelWindow?.floating() == true
        // Docked Window wraps content; floating Window supplies an exact, possibly compact height.
        historyRoot?.setMinimumHeight(0)
        val visibility = if (floating && !historyOpen) View.VISIBLE else View.GONE
        floatingFooter?.let { if (it.visibility != visibility) it.visibility = visibility }
        floatButton?.let { b ->
            val description = if (floating) "停靠输入法" else "悬浮输入法"
            if (b.contentDescription != description) {
                semantics(b, description)
                setIcon(b, if (floating) Icon.DOCK else Icon.FLOAT)
            }
        }
    }
    private fun setHistoryChildrenVisible(showHistory: Boolean) {
        val normal = if (showHistory) View.GONE else View.VISIBLE
        val history = if (showHistory) View.VISIBLE else View.GONE
        voiceToolbar?.visibility = normal
        voiceBody?.visibility = normal; voiceActions?.visibility = normal
        historyToolbar?.visibility = history
        historyPanel?.visibility = history
        historyScroll?.visibility = history
    }
    private fun renderHistoryLayout() {
        setHistoryChildrenVisible(historyOpen)
        renderPanelMode()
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
        historyConnection = null; historyGeneration = -1L; dismissHistoryMenu(); historySnapshot = null
        historyClear?.isEnabled = false
        historyPanel?.removeAllViews()
        renderHistoryLayout()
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
        historyOpen = true; renderHistoryLayout()
        bindEnter()
        requestHistory(null)
    }
    private fun requestHistory(deleteId: String?) {
        val expected = session ?: return
        val revision = expected.revision()
        if (!historyOpen || !eligible() || !isInputViewShown || controller?.busy() != false || deviceLocked()) { closeHistory(); return }
        val epoch = ++historyEpoch
        dismissHistoryMenu()
        historyClear?.isEnabled = false
        // Keep the old cards visible but inert until a mutation has actually completed.
        if (deleteId == null) historyPanel?.removeAllViews()
        historyPanel?.addView(TextView(historyPanel!!.context).apply {
            text = if (deleteId == null) "正在加载文字历史；等待此前保存完成…" else "正在删除；保存成功前仍保留原记录…"
        })
        val store = graph?.imeHistory()
        if (store == null) { historyMessage("历史暂不可用；请返回后重试。"); return }
        val weak = WeakReference(this)
        val main = historyMain
        val callback = org.llmasr.minimal.ime.ImeHistoryStore.Callback { snapshot ->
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
        val panel = historyPanel ?: return
        panel.removeAllViews(); panel.addView(TextView(panel.context).apply { text = message })
    }
    private fun historyValid(expected: ImeSession, revision: Long, epoch: Long): Boolean = try {
        Looper.myLooper() == Looper.getMainLooper() && alive && historyOpen && historyEpoch == epoch &&
            historyGeneration == inputViewGeneration && inputView?.isAttachedToWindow == true &&
            session === expected && expected.valid() && expected.revision() == revision &&
            eligible() && isInputViewShown && controller?.busy() == false && !deviceLocked()
    } catch (ignored: RuntimeException) { false }
    private var historySnapshot: org.llmasr.minimal.ime.ImeHistoryStore.Snapshot? = null
    private fun showHistory(snapshot: org.llmasr.minimal.ime.ImeHistoryStore.Snapshot, expected: ImeSession, revision: Long, epoch: Long) {
        if (!historyValid(expected, revision, epoch)) return
        historySnapshot = snapshot
        val panel = historyPanel ?: return
        panel.removeAllViews()
        if (!snapshot.available) {
            historyMessage(if (snapshot.failure == org.llmasr.minimal.ime.ImeHistoryStore.Failure.WRITE)
                "文字历史保存失败；未确认保存的记录可能丢失，原文件未被主动清空。"
                else "文字历史读取失败；已保留原文件，不会覆盖为零条。")
            return
        }
        historyClear?.apply {
            isEnabled = snapshot.records.isNotEmpty()
            setOnClickListener {
                if (isEnabled && historyValid(expected, revision, epoch) && historyMenu == null) requestHistory("")
            }
        }
        if (snapshot.records.isEmpty()) panel.addView(TextView(panel.context).apply { text = "暂无文字历史" })
        var row: LinearLayout? = null
        for ((index, entry) in snapshot.records.withIndex()) {
            if (index % 2 == 0) {
                row = LinearLayout(panel.context); panel.addView(row, LinearLayout.LayoutParams(-1, -2))
            }
            historyCard(row!!, entry, index + 1, expected, revision, epoch)
        }
        if (snapshot.records.size % 2 == 1) row?.addView(View(panel.context), LinearLayout.LayoutParams(0, 0, 1f))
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
        val popup = historyMenu ?: return
        historyMenu = null
        popup.dismiss()
        if (renew) renewHistoryCards()
    }
    private fun renewHistoryCards() {
        val expected = session ?: return
        val revision = expected.revision(); val oldEpoch = historyEpoch
        val snapshot = historySnapshot ?: return
        if (historyValid(expected, revision, oldEpoch)) showHistory(snapshot, expected, revision, ++historyEpoch)
    }
    private fun historyMenu(anchor: Button, entry: ImeHistory, expected: ImeSession, revision: Long, epoch: Long) {
        if (!historyValid(expected, revision, epoch) || !anchor.isAttachedToWindow || historyMenu != null) return
        val menu = LinearLayout(anchor.context).apply { orientation = LinearLayout.VERTICAL }
        val content = ScrollView(anchor.context).apply { addView(menu) }
        val width = minOf((historyPanel?.width ?: dp(208)).coerceAtLeast(anchor.width), dp(208))
        val popup = PopupWindow(content, width, -2, true).apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.WHITE))
            isOutsideTouchable = true
            inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
            elevation = dp(8).toFloat()
        }
        historyMenu = popup
        popup.setOnDismissListener {
            if (historyMenu === popup) { historyMenu = null; renewHistoryCards() }
        }
        fun admitted() = historyMenu === popup && popup.isShowing && historyValid(expected, revision, epoch)
        fun option(label: String, description: String, action: Runnable) {
            button(menu, label, description, null, action).apply {
                setTextSize(16f)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
        }
        option("复制", "复制此条文字历史") {
            if (admitted()) {
                dismissHistoryMenu(true)
                try {
                    if (deviceLocked()) return@option
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager?
                    if (clipboard == null) historyFeedback("复制失败，请重试。") else {
                        val clip = ClipData.newPlainText("文字历史", entry.originalText)
                        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                        if (deviceLocked()) return@option
                        clipboard.setPrimaryClip(clip)
                        historyFeedback("已复制文字。")
                    }
                } catch (ignored: RuntimeException) { historyFeedback("复制失败，请重试。") }
            }
        }
        option("编辑", "编辑此条文字历史") {
            if (admitted() && !deviceLocked() && permitted()) { dismissHistoryMenu(); launchEditor(entry, entry.originalText) }
        }
        option("删除", "删除此条文字历史，无法撤销") { if (admitted()) { dismissHistoryMenu(); requestHistory(entry.id) } }
        option("取消", "取消文字操作") { if (admitted()) dismissHistoryMenu(true) }
        try { popup.showAsDropDown(anchor, 0, 0, android.view.Gravity.START) }
        catch (ignored: RuntimeException) { if (historyMenu === popup) dismissHistoryMenu(true) }
    }
    private fun historyCard(row: LinearLayout, entry: ImeHistory, number: Int, expected: ImeSession, revision: Long, epoch: Long) {
        var clickAllowed = true
        var downX = 0f; var downY = 0f; var pointer = -1; var direction = 0
        val card = actionButton(row.context, entry.originalText, "输入第${number}条文字历史：${entry.originalText}；长按可复制、编辑或删除")
        card.setTextSize(14f)
        // The slot keeps its weight and clips the moving card so it never covers the other column.
        val slot = FrameLayout(row.context).apply { clipChildren = true }
        row.addView(slot, LinearLayout.LayoutParams(0, -2, 1f))
        slot.addView(card, FrameLayout.LayoutParams(-1, -2))
        fun settleCard() {
            if (card.translationX != 0f) card.animate().translationX(0f).setDuration(160L).start()
        }
        fun admitted() = historyValid(expected, revision, epoch) && card.isAttachedToWindow && card.isShown
        card.setOnClickListener {
            if (clickAllowed && admitted()) { clickAllowed = false; confirmHistory(entry, expected, revision, epoch) }
        }
        card.setOnLongClickListener {
            if (!admitted()) false else { clickAllowed = false; pointer = -1; direction = -1; settleCard(); historyMenu(card, entry, expected, revision, epoch); true }
        }
        card.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(view: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(view, info)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(HISTORY_ACTIONS, "复制、编辑或删除此条文字历史"))
            }
            override fun performAccessibilityAction(view: View, action: Int, args: android.os.Bundle?): Boolean {
                if (action != HISTORY_ACTIONS) return super.performAccessibilityAction(view, action, args)
                if (!admitted()) return false
                clickAllowed = false; pointer = -1; direction = -1; settleCard(); historyMenu(card, entry, expected, revision, epoch); return true
            }
        }
        val slop = ViewConfiguration.get(card.context).scaledTouchSlop.toFloat()
        card.setOnTouchListener { _, event ->
            // Local coordinates move with the card; classify and track in stable screen coordinates.
            val dx = event.rawX - downX
            val dy = kotlin.math.abs(event.rawY - downY)
            val distance = kotlin.math.abs(dx)
            val beyondSlop = distance > slop || dy > slop
            val horizontal = distance > dy * 1.5f
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!admitted() || historyMenu != null) {
                        clickAllowed = false; pointer = -1; direction = -1; true
                    } else {
                        card.animate().cancel(); card.translationX = 0f
                        downX = event.rawX; downY = event.rawY; pointer = event.getPointerId(0); direction = 0; clickAllowed = true; false
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                    pointer = -1; direction = -1; clickAllowed = false; card.cancelLongPress(); card.isPressed = false
                    settleCard(); false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount != 1 || event.getPointerId(0) != pointer) { direction = -1; clickAllowed = false; settleCard() }
                    if (beyondSlop) {
                        clickAllowed = false; card.cancelLongPress(); card.isPressed = false
                        if (direction == 0) direction = if (horizontal) 1 else -1
                    }
                    if (direction == 1) {
                        slot.requestDisallowInterceptTouchEvent(true)
                        val travel = card.width * 0.8f // Keep some of the card visible during the gesture.
                        card.translationX = dx.coerceIn(-travel, travel)
                    }
                    direction == 1
                }
                MotionEvent.ACTION_UP -> {
                    if (beyondSlop) clickAllowed = false
                    val swipe = pointer >= 0 && event.pointerCount == 1 && event.getPointerId(0) == pointer && direction == 1 &&
                        distance >= maxOf(dp(48).toFloat(), slop * 3) && horizontal
                    val consumed = !clickAllowed
                    pointer = -1; direction = -1
                    if (swipe && admitted() && historyMenu == null) requestHistory(entry.id)
                    else settleCard()
                    if (consumed) { card.cancelLongPress(); card.isPressed = false }
                    consumed
                }
                else -> false
            }
        }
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
        private const val HISTORY_ACTIONS = 0x01020020
        private fun key(info: EditorInfo?): String = if (info == null) "" else java.lang.String.valueOf(info.packageName) + ":" + info.fieldId + ":" + java.lang.String.valueOf(info.fieldName) + ":" + info.inputType + ":" + info.imeOptions
    }
}
