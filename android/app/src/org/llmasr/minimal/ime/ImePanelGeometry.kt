package org.llmasr.minimal.ime

import kotlin.math.roundToInt

/** Service-lifetime presentation state. No editor, text, IO or platform ownership. */
class ImePanelGeometry {
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = (right.toLong() - left).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        val height: Int get() = (bottom.toLong() - top).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    }
    private var viewport = Box(0, 0, 0, 0)
    private var density = 1f
    private var normalizedX = 0.5
    private var normalizedY = 1.0
    private var pointer = -1
    private var downX = 0f
    private var downY = 0f
    private var anchorLeft = 0
    private var anchorTop = 0
    private var dragging = false
    var floating = false
        private set
    var placement = Box(0, 0, 0, 0)
        private set
    val activePointer: Int get() = pointer

    fun viewport(bounds: Box, scale: Float): Boolean {
        val safeScale = if (scale.isFinite() && scale > 0f) scale.coerceAtMost(16f) else 1f
        val safe = Box(bounds.left, bounds.top, bounds.right.coerceAtLeast(bounds.left), bounds.bottom.coerceAtLeast(bounds.top))
        if (safe != viewport || density != safeScale) cancelDrag()
        viewport = safe; density = safeScale
        val fellBack = floating && !canFloat()
        if (fellBack) floating = false
        layout()
        return fellBack
    }
    fun toggle(): Boolean {
        cancelDrag()
        floating = !floating && canFloat()
        layout()
        return floating
    }
    fun reset() { cancelDrag(); normalizedX = 0.5; normalizedY = 1.0; layout() }
    fun nudge(dx: Int, dy: Int) {
        if (!floating) return
        cancelDrag(); place(placement.left.toLong() + dx, placement.top.toLong() + dy)
    }
    fun down(id: Int, x: Float, y: Float): Boolean {
        if (!floating || pointer != -1 || id < 0 || !x.isFinite() || !y.isFinite()) return false
        pointer = id; downX = x; downY = y
        anchorLeft = placement.left; anchorTop = placement.top; dragging = false
        return true
    }
    fun move(id: Int, x: Float, y: Float): Boolean {
        if (id != pointer || pointer == -1) return false
        if (!x.isFinite() || !y.isFinite()) { cancelDrag(); return false }
        val dx = x - downX; val dy = y - downY
        if (!dragging && dx * dx + dy * dy <= dp(8).toFloat() * dp(8)) return false
        dragging = true
        place(anchorLeft.toLong() + dx.roundToInt(), anchorTop.toLong() + dy.roundToInt())
        return true
    }
    fun up(id: Int) { if (id == pointer) cancelDrag() }
    fun cancelDrag() { pointer = -1; dragging = false }
    private fun dp(value: Int): Int = (value * density).roundToInt()
    private fun canFloat(): Boolean = viewport.width >= dp(280) && viewport.height >= dp(240)
    private fun floatingArea(): Box {
        val x = minOf(dp(8), ((viewport.width - dp(280)) / 2).coerceAtLeast(0))
        val y = minOf(dp(8), ((viewport.height - dp(240)) / 2).coerceAtLeast(0))
        return Box(viewport.left + x, viewport.top + y, viewport.right - x, viewport.bottom - y)
    }
    private fun layout() {
        if (!floating) {
            placement = Box(viewport.left, viewport.bottom - minOf(dp(360), viewport.height), viewport.right, viewport.bottom)
            return
        }
        val area = floatingArea()
        val width = minOf(dp(360), area.width); val height = minOf(dp(360), area.height)
        val x = area.left + ((area.width - width) * normalizedX).roundToInt()
        val y = area.top + ((area.height - height) * normalizedY).roundToInt()
        placement = Box(x, y, x + width, y + height)
    }
    private fun place(left: Long, top: Long) {
        val area = floatingArea()
        val width = placement.width; val height = placement.height
        val maxX = area.right - width; val maxY = area.bottom - height
        val x = left.coerceIn(area.left.toLong(), maxX.toLong()).toInt()
        val y = top.coerceIn(area.top.toLong(), maxY.toLong()).toInt()
        placement = Box(x, y, x + width, y + height)
        normalizedX = if (maxX == area.left) 0.5 else (x - area.left).toDouble() / (maxX - area.left)
        normalizedY = if (maxY == area.top) 1.0 else (y - area.top).toDouble() / (maxY - area.top)
    }
}
