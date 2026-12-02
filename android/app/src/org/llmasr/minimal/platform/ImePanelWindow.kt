package org.llmasr.minimal.platform

import android.graphics.Color
import android.graphics.Rect
import android.inputmethodservice.InputMethodService
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import org.llmasr.minimal.ime.ImePanelGeometry
import org.llmasr.minimal.ime.ImePanelGeometry.Gesture

/** Main-thread IME-only presentation adapter. Never owns an editor or a voice action. */
class ImePanelWindow(private val window: Window, private val geometry: ImePanelGeometry,
                     private val changed: Runnable, private val save: Runnable) {
    private val panelGravity = android.view.Gravity.TOP or android.view.Gravity.LEFT
    private var generation = 0L
    private var host: FrameLayout? = null
    private var panel: View? = null
    private var grips: List<View> = emptyList()
    private var awaitingFloatLayout = false
    private var floatMeasureReady = false
    private val originalBackground = window.decorView.background
    private var requestedFloat = geometry.preferredFloating
    private var active = false
    private var lastViewport: ImePanelGeometry.Box? = null
    private val decorListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> sync() }
    private val stageListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> sync() }
    private var pending: Runnable? = null
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            requestedFloat = geometry.preferredFloating
            awaitingFloatLayout = requestedFloat; floatMeasureReady = false
            configure(); schedule(generation); changed.run()
        }
        override fun onViewDetachedFromWindow(view: View) {
            cancelGesture()
            pending?.let { window.decorView.removeCallbacks(it) }; pending = null
        }
    }

    fun attach(content: View, dragHandle: View, leftGrip: View, rightGrip: View): View {
        detach()
        active = true
        requestedFloat = geometry.preferredFloating
        awaitingFloatLayout = requestedFloat
        val token = generation
        val stage = object : FrameLayout(content.context) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                // Use both current parent constraints, never the last dock layout or physical display size.
                floatMeasureReady = requestedFloat && isAttachedToWindow && bounded(widthSpec) && bounded(heightSpec)
                if (requestedFloat && (!floatMeasureReady || width != View.MeasureSpec.getSize(widthSpec) ||
                    height != View.MeasureSpec.getSize(heightSpec))) {
                    cancelGesture(); awaitingFloatLayout = true; panel?.visibility = View.INVISIBLE
                }
                super.onMeasure(if (floatMeasureReady) exact(widthSpec) else widthSpec,
                    if (floatMeasureReady) exact(heightSpec) else heightSpec)
            }
            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                super.onLayout(changed, left, top, right, bottom)
                // onLayout runs even when bounds did not change; OnLayoutChange alone misses reattachment.
                if (floatMeasureReady && width == measuredWidth && height == measuredHeight) awaitingFloatLayout = false
                sync()
            }
        }
        stage.isClickable = false; stage.isFocusable = false
        stage.addView(content, panelParams(-1, -2))
        host = stage; panel = content
        grips = listOf(dragHandle, leftGrip, rightGrip)
        stage.setOnApplyWindowInsetsListener { _, insets -> sync(); insets }
        content.addOnLayoutChangeListener(decorListener)
        stage.addOnLayoutChangeListener(stageListener)
        stage.addOnAttachStateChangeListener(attachment)
        window.decorView.addOnLayoutChangeListener(decorListener)
        bindGrip(dragHandle, token, Gesture.MOVE, moveActions)
        bindGrip(leftGrip, token, Gesture.RESIZE_LEFT, resizeActions)
        bindGrip(rightGrip, token, Gesture.RESIZE_RIGHT, resizeActions)
        configure(); schedule(token)
        return stage
    }
    private fun bounded(spec: Int) = View.MeasureSpec.getSize(spec) > 0 && View.MeasureSpec.getMode(spec) != View.MeasureSpec.UNSPECIFIED
    private fun exact(spec: Int) = View.MeasureSpec.makeMeasureSpec(View.MeasureSpec.getSize(spec), View.MeasureSpec.EXACTLY)

    private fun bindGrip(grip: View, token: Long, gesture: Gesture, actions: List<Pair<Int, String>>) {
        grip.setOnTouchListener { view, event ->
            if (view !== grip || (event.actionMasked == MotionEvent.ACTION_DOWN && !gripAdmitted(grip, token))) false
            else touch(token, gesture, event)
        }
        grip.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(view: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(view, info)
                for ((id, label) in actions) info.addAction(AccessibilityNodeInfo.AccessibilityAction(id, label))
            }
            override fun performAccessibilityAction(view: View, action: Int, args: Bundle?): Boolean {
                if (view !== grip || !gripAdmitted(grip, token)) return false
                if (actions.none { it.first == action }) return super.performAccessibilityAction(view, action, args)
                applyAction(gesture, action)
                return true
            }
        }
    }
    // Only new admissions inspect the grip: active resize MOVE/UP/CANCEL must still settle normally.
    private fun gripAdmitted(grip: View, token: Long): Boolean =
        grips.any { it === grip } && grip.isAttachedToWindow && grip.isShown && canManipulate(token)
    private fun applyAction(gesture: Gesture, action: Int) {
        val step = dp(32)
        when (action) {
            LEFT -> geometry.nudge(-step, 0)
            RIGHT -> geometry.nudge(step, 0)
            UP -> geometry.nudge(0, -step)
            DOWN -> geometry.nudge(0, step)
            RESET -> geometry.reset()
            GROW -> geometry.resizeStep(gesture, step)
            SHRINK -> geometry.resizeStep(gesture, -step)
        }
        applyPlacement(); save.run()
    }
    fun floating(): Boolean = requestedFloat
    fun toggle() {
        if (!active) return
        cancelGesture()
        requestedFloat = !requestedFloat
        geometry.preferFloating(requestedFloat)
        awaitingFloatLayout = requestedFloat
        floatMeasureReady = false
        configure(); schedule(generation); changed.run(); save.run()
    }
    /** Retry only on a new show/configuration/attachment, not on every dock layout. */
    fun retryFloating() {
        if (!active || requestedFloat || !geometry.preferredFloating) return
        requestedFloat = true; awaitingFloatLayout = true; floatMeasureReady = false
        configure(); schedule(generation); changed.run()
    }
    fun configure() {
        window.setLayout(-1, if (requestedFloat) -1 else -2)
        window.setBackgroundDrawable(if (requestedFloat) android.graphics.drawable.ColorDrawable(Color.TRANSPARENT) else originalBackground)
        host?.layoutParams?.let { params -> params.height = if (requestedFloat) -1 else -2; host?.layoutParams = params }
        if (!requestedFloat) {
            panel?.layoutParams = panelParams(-1, -2)
            panel?.translationX = 0f; panel?.translationY = 0f
            panel?.visibility = View.VISIBLE
        } else if (awaitingFloatLayout) {
            // Never show a translated MATCH_PARENT dock child while the full stage is being measured.
            panel?.visibility = View.INVISIBLE
        }
        host?.requestLayout(); host?.requestApplyInsets()
    }
    private fun panelParams(width: Int, height: Int): FrameLayout.LayoutParams =
        FrameLayout.LayoutParams(width, height, panelGravity)

    private fun schedule(token: Long) {
        pending?.let { window.decorView.removeCallbacks(it) }
        val update = Runnable { if (current(token)) sync() }
        pending = update; window.decorView.post(update)
    }
    private fun current(token: Long): Boolean = active && token == generation && host?.isAttachedToWindow == true
    private fun canManipulate(token: Long): Boolean {
        val content = panel ?: return false
        return current(token) && requestedFloat && geometry.floating && !awaitingFloatLayout &&
            content.isShown && settled(content, geometry.placement) && laidOutInsideViewport(content)
    }
    private fun settled(content: View, box: ImePanelGeometry.Box) =
        content.width == box.width && content.height == box.height && content.left == 0 && content.top == 0 &&
            content.translationX == box.left.toFloat() && content.translationY == box.top.toFloat()
    private fun dp(n: Int): Int = (n * window.decorView.resources.displayMetrics.density + 0.5f).toInt()
    @Suppress("DEPRECATION")
    private fun viewport(): ImePanelGeometry.Box {
        val stage = host ?: return ImePanelGeometry.Box(0, 0, 0, 0)
        val decor = window.decorView
        val at = IntArray(2); stage.getLocationInWindow(at)
        val insets = decor.rootWindowInsets
        // Side system-gesture bands describe Back arbitration, not pixels hidden by system UI.
        // Do not exclude them from horizontal placement or request gesture exclusion. Keep the
        // existing vertical gesture policy; real side bars/cutouts still constrain both APIs.
        val gestures = insets?.systemGestureInsets
        if (android.os.Build.VERSION.SDK_INT >= 30 && insets != null) {
            val safe = Api30.safe(insets)
            return ImePanelGeometry.Box(maxOf(0, safe.left - at[0]), maxOf(0, maxOf(safe.top, gestures?.top ?: 0) - at[1]),
                minOf(stage.width, decor.width - safe.right - at[0]),
                minOf(stage.height, decor.height - maxOf(safe.bottom, gestures?.bottom ?: 0) - at[1]))
        }
        val cutout = insets?.displayCutout
        val left = maxOf(insets?.systemWindowInsetLeft ?: 0, cutout?.safeInsetLeft ?: 0)
        val top = maxOf(insets?.systemWindowInsetTop ?: 0, cutout?.safeInsetTop ?: 0, gestures?.top ?: 0)
        val right = maxOf(insets?.systemWindowInsetRight ?: 0, cutout?.safeInsetRight ?: 0)
        val bottom = maxOf(insets?.systemWindowInsetBottom ?: 0, cutout?.safeInsetBottom ?: 0, gestures?.bottom ?: 0)
        // Intersect window-coordinate occlusion with the current stage, never Type.ime()
        // or physical display bounds. An already inset parent is not inset a second time.
        return ImePanelGeometry.Box(maxOf(0, left - at[0]), maxOf(0, top - at[1]),
            minOf(stage.width, decor.width - right - at[0]), minOf(stage.height, decor.height - bottom - at[1]))
    }
    private fun sync() {
        if (!current(generation) || !requestedFloat) return
        if (awaitingFloatLayout) { cancelGesture(); return }
        val stage = host ?: return
        if (stage.width <= 0 || stage.height <= 0) {
            cancelGesture(); lastViewport = null
            panel?.visibility = View.INVISIBLE
            return
        }
        val bounds = viewport()
        if (bounds != lastViewport) { cancelGesture(); lastViewport = bounds }
        geometry.viewport(bounds, stage.resources.displayMetrics.density)
        if (!geometry.floating) {
            // Temporary dock is not a user choice and must not erase persistent floating intent.
            requestedFloat = false; configure(); changed.run()
            return
        }
        applyPlacement()
    }
    private fun applyPlacement() {
        val content = panel ?: return
        if (!requestedFloat || !geometry.floating) return
        val box = geometry.placement
        val params = content.layoutParams as FrameLayout.LayoutParams
        val resized = params.width != box.width || params.height != box.height
        if (resized) {
            params.width = box.width; params.height = box.height; content.layoutParams = params
        }
        // Until the child is re-laid out, retain only a safe old rectangle. In particular,
        // do not translate the old wider child to the new right-shifted origin during a shrink.
        val settled = content.width == box.width && content.height == box.height && content.left == 0 && content.top == 0
        var moved = false
        if (settled) {
            moved = content.translationX != box.left.toFloat() || content.translationY != box.top.toFloat()
            content.translationX = box.left.toFloat(); content.translationY = box.top.toFloat()
        }
        val show = settled || (content.visibility == View.VISIBLE && laidOutInsideViewport(content))
        val visibility = if (show) View.VISIBLE else View.INVISIBLE
        val changedVisibility = content.visibility != visibility
        if (changedVisibility) content.visibility = visibility
        if (moved || resized || changedVisibility) host?.requestApplyInsets()
        // toggle() published while the new floating panel was invisible. Refresh action
        // availability when placement actually reveals it, not on every move/resize.
        if (changedVisibility && show) changed.run()
    }
    private fun laidOutInsideViewport(content: View): Boolean {
        val bounds = lastViewport ?: return false
        val left = content.left + content.translationX
        val top = content.top + content.translationY
        return left >= bounds.left && top >= bounds.top && left + content.width <= bounds.right && top + content.height <= bounds.bottom
    }
    private fun touch(token: Long, gesture: Gesture, event: MotionEvent): Boolean {
        if (!current(token) || !requestedFloat || !geometry.floating) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN && !canManipulate(token)) return false
        val index = event.actionIndex
        when (event.actionMasked) {
            // Screen coordinates stay stable while the panel translates or resizes under the pointer.
            MotionEvent.ACTION_DOWN -> return geometry.down(event.getPointerId(index), event.getRawX(index), event.getRawY(index), gesture)
            MotionEvent.ACTION_MOVE -> {
                val activeIndex = event.findPointerIndex(geometry.activePointer)
                if (activeIndex < 0) geometry.cancelDrag()
                else if (geometry.move(geometry.activePointer, event.getRawX(activeIndex), event.getRawY(activeIndex))) applyPlacement()
            }
            MotionEvent.ACTION_POINTER_UP -> { if (event.getPointerId(index) == geometry.activePointer) finishGesture() }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finishGesture()
        }
        return true
    }
    fun insets(out: InputMethodService.Insets, shown: Boolean): Boolean {
        if (!requestedFloat) return false
        out.contentTopInsets = window.decorView.height
        out.visibleTopInsets = window.decorView.height
        out.touchableInsets = InputMethodService.Insets.TOUCHABLE_INSETS_REGION
        out.touchableRegion.setEmpty()
        val stage = host; val content = panel
        if (shown && !awaitingFloatLayout && geometry.floating && current(generation) && stage != null && content != null &&
            stage.width > 0 && stage.height > 0 && content.width > 0 && content.height > 0 && content.isShown) {
            val at = IntArray(2); stage.getLocationInWindow(at)
            val contentAt = IntArray(2); content.getLocationInWindow(contentAt)
            // Use the actual laid-out origin (including translation), not assumed gravity/geometry coordinates.
            val region = Rect(contentAt[0], contentAt[1], contentAt[0] + content.width, contentAt[1] + content.height)
            if (region.intersect(at[0], at[1], at[0] + stage.width, at[1] + stage.height) &&
                region.intersect(0, 0, window.decorView.width, window.decorView.height)) out.touchableRegion.set(region)
        }
        return true
    }
    private fun finishGesture() {
        if (geometry.activePointer < 0) return
        geometry.cancelDrag(); save.run()
    }
    fun cancelGesture() { geometry.cancelDrag() }
    fun detach() {
        active = false; generation++; cancelGesture(); lastViewport = null
        floatMeasureReady = false; awaitingFloatLayout = false
        pending?.let { window.decorView.removeCallbacks(it) }; pending = null
        window.decorView.removeOnLayoutChangeListener(decorListener)
        host?.removeOnLayoutChangeListener(stageListener); host?.removeOnAttachStateChangeListener(attachment)
        host?.setOnApplyWindowInsetsListener(null)
        panel?.removeOnLayoutChangeListener(decorListener)
        for (grip in grips) { grip.setOnTouchListener(null); grip.accessibilityDelegate = null }
        host = null; panel = null; grips = emptyList()
    }
    @android.annotation.TargetApi(30)
    private object Api30 {
        fun safe(insets: WindowInsets): android.graphics.Insets = insets.getInsets(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
    }
    companion object {
        private const val LEFT = 0x01020001
        private const val RIGHT = 0x01020002
        private const val UP = 0x01020003
        private const val DOWN = 0x01020004
        private const val RESET = 0x01020005
        private const val GROW = 0x01020006
        private const val SHRINK = 0x01020007
        private val moveActions = listOf(LEFT to "向左移动悬浮输入法", RIGHT to "向右移动悬浮输入法",
            UP to "向上移动悬浮输入法", DOWN to "向下移动悬浮输入法", RESET to "重置悬浮位置和大小")
        private val resizeActions = listOf(GROW to "放大悬浮输入法", SHRINK to "缩小悬浮输入法")
    }
}
