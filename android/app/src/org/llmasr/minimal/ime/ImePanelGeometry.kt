package org.llmasr.minimal.ime

import kotlin.math.roundToInt

/** Small UI-only state projected into the current safe viewport. No editor, text or IO ownership. */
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
    private var anchor = placementOrigin
    private var gesture = Gesture.MOVE
    private var dragging = false
    private var preferredWidth = DEFAULT_DP.toDouble()
    private var preferredHeight = DEFAULT_DP.toDouble()

    enum class Gesture { MOVE, RESIZE_LEFT, RESIZE_RIGHT }
    var preferredFloating = false
        private set
    var floating = false
        private set
    var placement = placementOrigin
        private set
    val activePointer: Int get() = pointer

    fun viewport(bounds: Box, scale: Float): Boolean {
        val safeScale = if (scale.isFinite() && scale > 0f) scale.coerceAtMost(16f) else 1f
        val safe = Box(bounds.left, bounds.top, bounds.right.coerceAtLeast(bounds.left), bounds.bottom.coerceAtLeast(bounds.top))
        if (safe == viewport && density == safeScale) return false
        cancelDrag()
        viewport = safe; density = safeScale
        val wasFloating = floating
        floating = preferredFloating && canFloat()
        layout()
        return wasFloating && !floating
    }
    fun toggle(): Boolean = preferFloating(!preferredFloating)
    fun preferFloating(value: Boolean): Boolean {
        cancelDrag()
        preferredFloating = value
        floating = value && canFloat()
        layout()
        return floating
    }
    /** Versioned, bounded metadata only. Reject the whole record rather than partially trust it. */
    fun restore(encoded: String?) {
        preferFloating(false); reset()
        if (encoded == null || encoded.length > 256) return
        val parts = encoded.split('|')
        if (parts.size != 6 || parts[0] != "1" || parts[1] !in listOf("0", "1")) return
        val numbers = parts.drop(2).map { it.toDoubleOrNull() ?: return }
        if (numbers.any { !it.isFinite() } || numbers[0] !in 0.0..1.0 || numbers[1] !in 0.0..1.0 ||
            numbers[2] !in MIN_WIDTH_DP.toDouble()..600.0 || numbers[3] !in MIN_HEIGHT_DP.toDouble()..560.0) return
        normalizedX = numbers[0]; normalizedY = numbers[1]
        preferredWidth = numbers[2]; preferredHeight = numbers[3]
        preferFloating(parts[1] == "1")
    }
    fun snapshot(): String = "1|${if (preferredFloating) 1 else 0}|$normalizedX|$normalizedY|$preferredWidth|$preferredHeight"
    fun reset() {
        cancelDrag()
        normalizedX = 0.5; normalizedY = 1.0
        preferredWidth = DEFAULT_DP.toDouble(); preferredHeight = DEFAULT_DP.toDouble()
        layout()
    }
    fun nudge(dx: Int, dy: Int) {
        if (!floating) return
        cancelDrag(); place(placement.left.toLong() + dx, placement.top.toLong() + dy)
    }
    @JvmOverloads
    fun down(id: Int, x: Float, y: Float, action: Gesture = Gesture.MOVE): Boolean {
        if (!floating || pointer != -1 || id < 0 || !x.isFinite() || !y.isFinite()) return false
        pointer = id; downX = x; downY = y
        anchor = placement; gesture = action; dragging = false
        return true
    }
    fun move(id: Int, x: Float, y: Float): Boolean {
        if (id != pointer || pointer == -1) return false
        if (!x.isFinite() || !y.isFinite()) { cancelDrag(); return false }
        val dx = x - downX; val dy = y - downY
        if (!dragging && dx * dx + dy * dy <= dp(8).toFloat() * dp(8)) return false
        dragging = true
        when (gesture) {
            Gesture.MOVE -> place(anchor.left.toLong() + dx.roundToInt(), anchor.top.toLong() + dy.roundToInt())
            else -> resize(anchor, gesture, dx.roundToInt().toLong(), dy.roundToInt())
        }
        return true
    }
    fun resizeStep(edge: Gesture, amount: Int) {
        if (!floating || edge == Gesture.MOVE) return
        cancelDrag()
        resize(placement, edge, if (edge == Gesture.RESIZE_LEFT) -amount.toLong() else amount.toLong(), amount)
    }
    private fun resize(start: Box, edge: Gesture, dx: Long, dy: Int) {
        val area = floatingArea()
        val fromLeft = edge == Gesture.RESIZE_LEFT
        val horizontalRoom = if (fromLeft) start.right - area.left else area.right - start.left
        val desiredWidth = start.width.toLong() + if (fromLeft) -dx else dx
        val width = desiredWidth.coerceIn(dp(MIN_WIDTH_DP).toLong(), minOf(horizontalRoom, maxWidth(area)).toLong()).toInt()
        val height = (start.height.toLong() + dy).coerceIn(dp(MIN_HEIGHT_DP).toLong(),
            minOf(area.bottom - start.top, maxHeight(area)).toLong()).toInt()
        // Do not overwrite an unmodified preference when the viewport temporarily constrains an axis.
        if (width != placement.width) preferredWidth = (width.toDouble() / density).coerceIn(MIN_WIDTH_DP.toDouble(), 600.0)
        if (height != placement.height) preferredHeight = (height.toDouble() / density).coerceIn(MIN_HEIGHT_DP.toDouble(), 560.0)
        val left = if (fromLeft) start.right - width else start.left
        placement = Box(left, start.top, left + width, start.top + height)
        rememberPosition(area)
    }
    fun up(id: Int) { if (id == pointer) cancelDrag() }
    fun cancelDrag() { pointer = -1; dragging = false }
    private fun dp(value: Int): Int = (value * density).roundToInt()
    private fun canFloat(): Boolean = viewport.width >= dp(MIN_WIDTH_DP) + dp(TRAVEL_DP) &&
        viewport.height >= dp(MIN_HEIGHT_DP) + dp(TRAVEL_DP) + 2 * dp(MARGIN_DP)
    // Horizontal endpoints are the actual safe edges. Keep the established vertical breathing room.
    private fun floatingArea(): Box = Box(viewport.left, viewport.top + dp(MARGIN_DP),
        viewport.right, viewport.bottom - dp(MARGIN_DP))
    private fun layout() {
        if (!floating) {
            placement = Box(viewport.left, viewport.bottom - minOf(dp(360), viewport.height), viewport.right, viewport.bottom)
            return
        }
        val area = floatingArea()
        val width = (preferredWidth * density).roundToInt().coerceIn(dp(MIN_WIDTH_DP), maxWidth(area))
        val height = (preferredHeight * density).roundToInt().coerceIn(dp(MIN_HEIGHT_DP), maxHeight(area))
        val x = area.left + ((area.width - width) * normalizedX).roundToInt()
        val y = area.top + ((area.height - height) * normalizedY).roundToInt()
        placement = Box(x, y, x + width, y + height)
    }
    private fun maxWidth(area: Box) = minOf(dp(600), area.width - dp(TRAVEL_DP))
    private fun maxHeight(area: Box) = minOf(dp(560), area.height - dp(TRAVEL_DP))

    companion object {
        private val placementOrigin = Box(0, 0, 0, 0)
        private const val DEFAULT_DP = 320
        const val HEADER_DP = 48
        const val PRIMARY_DP = 64
        const val FOOTER_DP = 48
        const val PADDING_DP = 16
        const val MIN_BODY_DP = 64
        const val MIN_WIDTH_DP = 264
        const val MIN_HEIGHT_DP = HEADER_DP + PRIMARY_DP + FOOTER_DP + PADDING_DP + MIN_BODY_DP
        const val TRAVEL_DP = 32
        const val MARGIN_DP = 8
    }
    private fun place(left: Long, top: Long) {
        val area = floatingArea()
        val width = placement.width; val height = placement.height
        val maxX = area.right - width; val maxY = area.bottom - height
        val x = left.coerceIn(area.left.toLong(), maxX.toLong()).toInt()
        val y = top.coerceIn(area.top.toLong(), maxY.toLong()).toInt()
        placement = Box(x, y, x + width, y + height)
        rememberPosition(area)
    }
    private fun rememberPosition(area: Box) {
        normalizedX = (placement.left - area.left).toDouble() / (area.width - placement.width)
        normalizedY = (placement.top - area.top).toDouble() / (area.height - placement.height)
    }
}
