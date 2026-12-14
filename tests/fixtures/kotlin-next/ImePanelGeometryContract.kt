import org.llmasr.minimal.ime.ImePanelGeometry
import org.llmasr.minimal.ime.ImePanelGeometry.Box

/** Geometry feedback only. Service gestures and real window insets belong to the floating suite. */
object ImePanelGeometryContract {
    private fun travel(scale: Int, width: Int, height: Int) {
        // Same adversarial viewports and diagnostics as ImeSessionTest.twoAxisGeometry.
        val panel = ImePanelGeometry()
        val bounds = Box(13 * scale, 17 * scale, (13 + width) * scale, (17 + height) * scale)
        panel.viewport(bounds, scale.toFloat())
        check(panel.toggle())
        panel.nudge(-16 * scale, -16 * scale)
        val middle = panel.placement
        check(panel.down(3, 100f, 100f))
        val step = 12 * scale
        panel.move(3, 100f + step, 100f)
        if (panel.placement.left != middle.left + step || panel.placement.top != middle.top) {
            throw AssertionError("FLOAT_PHONE_HORIZONTAL_TRAVEL_REQUIRED")
        }
        panel.move(3, 100f, 100f + step)
        if (panel.placement.top != middle.top + step || panel.placement.left != middle.left) {
            throw AssertionError("FLOAT_TABLET_VERTICAL_TRAVEL_REQUIRED")
        }
        check(panel.viewport(Box(0, 0, 200, 150), scale.toFloat()))
        check(panel.activePointer == -1 && !panel.move(3, 100f, 100f))
        val saved = panel.snapshot()
        panel.viewport(bounds, scale.toFloat())
        val copy = ImePanelGeometry()
        copy.restore(saved)
        copy.viewport(bounds, scale.toFloat())
        check(copy.floating && copy.placement == panel.placement)
    }

    @JvmStatic fun main(args: Array<String>) {
        for (scale in 1..2) {
            travel(scale, 324, 700)
            travel(scale, 800, 340)
        }
        println("PASS IME panel geometry travel, cancellation and restore")
    }
}
