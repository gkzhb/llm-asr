package org.llmasr.minimal

import kotlin.math.abs

/** One gesture in the stationary card slot; once vertical it cannot become a delete. */
internal class ImeCardGesture(private val slop: Float, private val deleteDistance: Float) {
    enum class Result { PASS, DRAG, CANCEL_UP, REMOVE }
    private enum class Direction { UNDECIDED, VERTICAL, HORIZONTAL }
    private var direction = Direction.UNDECIDED
    private var cancelled = false

    /** Revoke all actions in the contact sequence, even after one of two fingers lifts. */
    fun cancelPointerSet(count: Int, originalOnly: Boolean): Boolean {
        if (count != 1 || !originalOnly) cancelled = true
        return cancelled
    }

    fun update(dx: Float, dy: Float, released: Boolean): Result {
        if (cancelled) return Result.CANCEL_UP
        val distance = abs(dx)
        val rise = abs(dy)
        val horizontal = distance > rise * 1.5f
        val beyond = distance > slop || rise > slop
        if (!released && direction == Direction.UNDECIDED && beyond) {
            direction = if (horizontal) Direction.HORIZONTAL else Direction.VERTICAL
        }
        if (!released) return if (direction == Direction.HORIZONTAL) Result.DRAG else Result.PASS
        if (direction == Direction.HORIZONTAL && distance >= deleteDistance && horizontal) return Result.REMOVE
        return if (direction == Direction.UNDECIDED && !beyond) Result.PASS else Result.CANCEL_UP
    }
}
