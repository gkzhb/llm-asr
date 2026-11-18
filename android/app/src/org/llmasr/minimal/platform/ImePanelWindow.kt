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

/** Main-thread IME-only presentation adapter. Never owns an editor or a voice action. */
class ImePanelWindow(private val window: Window, private val geometry: ImePanelGeometry,
                     private val changed: Runnable) {
    private val panelGravity = android.view.Gravity.TOP or android.view.Gravity.LEFT
    private var generation = 0L
    private var host: FrameLayout? = null
    private var panel: View? = null
    private var handle: View? = null
    private val originalBackground = window.decorView.background
    private var requestedFloat = geometry.floating
    private var active = false
    private var lastViewport: ImePanelGeometry.Box? = null
    private val decorListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> sync() }
    private var pending: Runnable? = null
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) { schedule(generation) }
        override fun onViewDetachedFromWindow(view: View) {
            cancelGesture()
            pending?.let { window.decorView.removeCallbacks(it) }; pending = null
        }
    }

    fun attach(content: View, dragHandle: View): View {
        detach()
        active = true
        val token = generation
        val stage = object : FrameLayout(content.context) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                // getHeight() describes the previous layout, not this traversal's space.
                // Use only bounded current parent constraints; never guess physical screen size.
                val available = View.MeasureSpec.getSize(heightSpec)
                val mode = View.MeasureSpec.getMode(heightSpec)
                val height = if (requestedFloat && isAttachedToWindow && available > 0 &&
                    (mode == View.MeasureSpec.EXACTLY || mode == View.MeasureSpec.AT_MOST))
                    View.MeasureSpec.makeMeasureSpec(available, View.MeasureSpec.EXACTLY) else heightSpec
                super.onMeasure(widthSpec, height)
            }
        }
        stage.isClickable = false; stage.isFocusable = false
        stage.addView(content, panelParams(-1, -2))
        host = stage; panel = content; handle = dragHandle
        stage.setOnApplyWindowInsetsListener { _, insets -> sync(); insets }
        content.addOnLayoutChangeListener(decorListener)
        stage.addOnLayoutChangeListener(decorListener)
        stage.addOnAttachStateChangeListener(attachment)
        window.decorView.addOnLayoutChangeListener(decorListener)
        dragHandle.setOnTouchListener { _, event -> touch(token, event) }
        dragHandle.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(view: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(view, info)
                for ((id, label) in accessibilityActions) info.addAction(AccessibilityNodeInfo.AccessibilityAction(id, label))
            }
            override fun performAccessibilityAction(view: View, action: Int, args: Bundle?): Boolean {
                if (!current(token)) return false
                val step = dp(32)
                when (action) {
                    LEFT -> geometry.nudge(-step, 0)
                    RIGHT -> geometry.nudge(step, 0)
                    UP -> geometry.nudge(0, -step)
                    DOWN -> geometry.nudge(0, step)
                    RESET -> geometry.reset()
                    else -> return super.performAccessibilityAction(view, action, args)
                }
                applyPlacement(); return true
            }
        }
        configure(); schedule(token)
        return stage
    }
    fun floating(): Boolean = requestedFloat
    fun toggle() {
        if (!active) return
        cancelGesture()
        requestedFloat = !requestedFloat
        if (!requestedFloat && geometry.floating) geometry.toggle()
        configure(); schedule(generation); changed.run()
    }
    fun configure() {
        window.setLayout(-1, if (requestedFloat) -1 else -2)
        window.setBackgroundDrawable(if (requestedFloat) android.graphics.drawable.ColorDrawable(Color.TRANSPARENT) else originalBackground)
        host?.layoutParams?.let { params -> params.height = if (requestedFloat) -1 else -2; host?.layoutParams = params }
        if (!requestedFloat) {
            panel?.layoutParams = panelParams(-1, -2)
            panel?.translationX = 0f; panel?.translationY = 0f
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
    private fun dp(n: Int): Int = (n * window.decorView.resources.displayMetrics.density + 0.5f).toInt()
    @Suppress("DEPRECATION")
    private fun viewport(): ImePanelGeometry.Box {
        val stage = host ?: return ImePanelGeometry.Box(0, 0, 0, 0)
        val decor = window.decorView
        val at = IntArray(2); stage.getLocationInWindow(at)
        val insets = decor.rootWindowInsets
        if (android.os.Build.VERSION.SDK_INT >= 30 && insets != null) {
            val safe = Api30.safe(insets)
            return ImePanelGeometry.Box(maxOf(0, safe.left - at[0]), maxOf(0, safe.top - at[1]),
                minOf(stage.width, decor.width - safe.right - at[0]), minOf(stage.height, decor.height - safe.bottom - at[1]))
        }
        val cutout = insets?.displayCutout
        val gestures = insets?.systemGestureInsets
        val left = maxOf(insets?.systemWindowInsetLeft ?: 0, cutout?.safeInsetLeft ?: 0, gestures?.left ?: 0)
        val top = maxOf(insets?.systemWindowInsetTop ?: 0, cutout?.safeInsetTop ?: 0, gestures?.top ?: 0)
        val right = maxOf(insets?.systemWindowInsetRight ?: 0, cutout?.safeInsetRight ?: 0, gestures?.right ?: 0)
        val bottom = maxOf(insets?.systemWindowInsetBottom ?: 0, cutout?.safeInsetBottom ?: 0, gestures?.bottom ?: 0)
        // Insets describe system bars/cutout/gestures of this IME window, never Type.ime().
        return ImePanelGeometry.Box(maxOf(0, left - at[0]), maxOf(0, top - at[1]),
            minOf(stage.width, decor.width - right - at[0]), minOf(stage.height, decor.height - bottom - at[1]))
    }
    private fun sync() {
        if (!current(generation) || !requestedFloat) return
        val stage = host ?: return
        if (stage.width <= 0 || stage.height <= 0) {
            cancelGesture(); lastViewport = null
            return
        }
        val bounds = viewport()
        if (bounds != lastViewport) { cancelGesture(); lastViewport = bounds }
        geometry.viewport(bounds, stage.resources.displayMetrics.density)
        if (!geometry.floating && !geometry.toggle()) {
            requestedFloat = false; configure(); changed.run()
            android.widget.Toast.makeText(stage.context, "窗口不足以双向移动，已恢复停靠输入法。", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        applyPlacement()
    }
    private fun applyPlacement() {
        val content = panel ?: return
        if (!requestedFloat || !geometry.floating) return
        val box = geometry.placement
        val params = content.layoutParams as FrameLayout.LayoutParams
        val gravity = panelGravity
        val moved = content.translationX != box.left.toFloat() || content.translationY != box.top.toFloat()
        val resized = params.width != box.width || params.height != box.height || params.gravity != gravity
        if (resized) {
            params.width = box.width; params.height = box.height; params.gravity = gravity; content.layoutParams = params
        }
        content.translationX = box.left.toFloat(); content.translationY = box.top.toFloat()
        if (moved || resized) host?.requestApplyInsets()
    }
    private fun touch(token: Long, event: MotionEvent): Boolean {
        if (!current(token) || !requestedFloat || !geometry.floating) return false
        val index = event.actionIndex
        when (event.actionMasked) {
            // Keep both axes in screen coordinates: footer-local coordinates move
            // with the translated panel and must never feed the drag delta.
            MotionEvent.ACTION_DOWN -> return geometry.down(event.getPointerId(index), event.getRawX(index), event.getRawY(index))
            MotionEvent.ACTION_MOVE -> {
                val activeIndex = event.findPointerIndex(geometry.activePointer)
                if (activeIndex < 0) geometry.cancelDrag()
                else if (geometry.move(geometry.activePointer, event.getRawX(activeIndex), event.getRawY(activeIndex))) applyPlacement()
            }
            MotionEvent.ACTION_POINTER_UP -> geometry.up(event.getPointerId(index))
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> geometry.cancelDrag()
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
        if (shown && geometry.floating && current(generation) && stage != null && content != null &&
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
    fun cancelGesture() { geometry.cancelDrag() }
    fun detach() {
        active = false; generation++; cancelGesture(); lastViewport = null
        pending?.let { window.decorView.removeCallbacks(it) }; pending = null
        window.decorView.removeOnLayoutChangeListener(decorListener)
        host?.removeOnLayoutChangeListener(decorListener); host?.removeOnAttachStateChangeListener(attachment)
        host?.setOnApplyWindowInsetsListener(null)
        panel?.removeOnLayoutChangeListener(decorListener)
        handle?.setOnTouchListener(null); handle?.accessibilityDelegate = null
        host = null; panel = null; handle = null
    }
    @android.annotation.TargetApi(30)
    private object Api30 {
        fun safe(insets: WindowInsets): android.graphics.Insets = insets.getInsets(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.systemGestures())
    }
    companion object {
        private const val LEFT = 0x01020001
        private const val RIGHT = 0x01020002
        private const val UP = 0x01020003
        private const val DOWN = 0x01020004
        private const val RESET = 0x01020005
        private val accessibilityActions = listOf(LEFT to "向左移动悬浮输入法", RIGHT to "向右移动悬浮输入法",
            UP to "向上移动悬浮输入法", DOWN to "向下移动悬浮输入法", RESET to "重置悬浮位置")
    }
}
