package dev.liepod.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class ClickWheelMathTest {

    private val outerRadius = 100.0
    private val ringRadius = 70.0

    private fun polar(angleDeg: Double, radius: Double = ringRadius): Pair<Double, Double> {
        val rad = Math.toRadians(angleDeg)
        return (cos(rad) * radius) to (sin(rad) * radius)
    }

    @Test
    fun test_clockwise_drag_across_pi_seam_emits_positive_ticks() {
        val tracker = ClickWheelTracker(detentsPerRev = 24) // 15° per tick
        val (sx, sy) = polar(170.0)
        val down = tracker.onDown(sx, sy, outerRadius)
        assertEquals(HitZone.RING, down.hitZone)

        val (ex, ey) = polar(-170.0)
        val move = tracker.onMove(ex, ey, outerRadius)

        assertEquals(20.0, move.deltaDegrees, 1e-6)
        assertEquals(20.0, move.cumulativeDeltaDegrees, 1e-6)
        assertTrue("Expected positive ticks across +170° -> -170° seam, got ${move.emittedTicks}", move.emittedTicks > 0)
        assertEquals(1, move.emittedTicks)
        assertTrue(move.isDragging)
        assertEquals(20.0, ClickWheelMath.unwrapDeltaDegrees(170.0, -170.0), 1e-6)
    }

    @Test
    fun test_anticlockwise_drag_across_pi_seam_emits_negative_ticks() {
        val tracker = ClickWheelTracker(detentsPerRev = 24) // 15° per tick
        val (sx, sy) = polar(-170.0)
        val down = tracker.onDown(sx, sy, outerRadius)
        assertEquals(HitZone.RING, down.hitZone)

        val (ex, ey) = polar(170.0)
        val move = tracker.onMove(ex, ey, outerRadius)

        assertEquals(-20.0, move.deltaDegrees, 1e-6)
        assertEquals(-20.0, move.cumulativeDeltaDegrees, 1e-6)
        assertTrue("Expected negative ticks across -170° -> +170° seam, got ${move.emittedTicks}", move.emittedTicks < 0)
        assertEquals(-1, move.emittedTicks)
        assertTrue(move.isDragging)
        assertEquals(-20.0, ClickWheelMath.unwrapDeltaDegrees(-170.0, 170.0), 1e-6)
    }

    @Test
    fun test_drag_suppresses_quadrant_button_release() {
        val tracker = ClickWheelTracker(detentsPerRev = 24) // 15° per tick
        val (sx, sy) = polar(-90.0) // top -> MENU
        val down = tracker.onDown(sx, sy, outerRadius)
        assertEquals(WheelButton.MENU, down.pressedButton)

        var totalTicks = 0
        var cancelled: WheelButton? = null
        for (stepAngle in listOf(-80.0, -70.0, -60.0, -50.0)) {
            val (mx, my) = polar(stepAngle)
            val move = tracker.onMove(mx, my, outerRadius)
            totalTicks += move.emittedTicks
            if (move.cancelledButton != null) {
                cancelled = move.cancelledButton
            }
        }

        val up = tracker.onUp()
        assertEquals(WheelButton.MENU, cancelled)
        assertEquals(2, totalTicks) // floor(40 / 15) == 2
        assertTrue(up.wasDragging)
        assertNull(up.releasedButton)
    }

    @Test
    fun test_tap_inside_center_circle_hits_select() {
        val tracker = ClickWheelTracker()
        val down = tracker.onDown(dx = 10.0, dy = -8.0, outerRadius = outerRadius)
        assertEquals(HitZone.CENTER, down.hitZone)
        assertEquals(WheelButton.SELECT, down.pressedButton)

        // Small jitter inside center must not emit scroll ticks or cancel SELECT.
        val move = tracker.onMove(dx = 14.0, dy = 5.0, outerRadius = outerRadius)
        assertEquals(0, move.emittedTicks)
        assertFalse(move.isDragging)
        assertNull(move.cancelledButton)

        val up = tracker.onUp()
        assertFalse(up.wasDragging)
        assertEquals(WheelButton.SELECT, up.releasedButton)
    }

    @Test
    fun test_quadrant_classification() {
        // Screen coordinates: +x right, +y down -> top is -90°, bottom is +90°, left is ±180°, right is 0°.
        assertEquals(WheelButton.MENU, ClickWheelMath.classifyQuadrant(-90.0))
        assertEquals(WheelButton.PLAY_PAUSE, ClickWheelMath.classifyQuadrant(90.0))
        assertEquals(WheelButton.PREV, ClickWheelMath.classifyQuadrant(180.0))
        assertEquals(WheelButton.PREV, ClickWheelMath.classifyQuadrant(-175.0))
        assertEquals(WheelButton.NEXT, ClickWheelMath.classifyQuadrant(0.0))

        // Verify via ClickWheelTracker onDown coordinates too.
        val tracker = ClickWheelTracker()
        assertEquals(WheelButton.MENU, tracker.onDown(0.0, -ringRadius, outerRadius).pressedButton)
        tracker.onUp()
        assertEquals(WheelButton.PLAY_PAUSE, tracker.onDown(0.0, ringRadius, outerRadius).pressedButton)
        tracker.onUp()
        assertEquals(WheelButton.PREV, tracker.onDown(-ringRadius, 0.0, outerRadius).pressedButton)
        tracker.onUp()
        assertEquals(WheelButton.NEXT, tracker.onDown(ringRadius, 0.0, outerRadius).pressedButton)
        tracker.onUp()
    }

    @Test
    fun test_outside_ring_is_ignored() {
        val tracker = ClickWheelTracker()
        val down = tracker.onDown(outerRadius * 1.15, 0.0, outerRadius)
        assertEquals(HitZone.OUTSIDE, down.hitZone)
        assertNull(down.pressedButton)

        val move = tracker.onMove(0.0, outerRadius * 1.15, outerRadius)
        assertEquals(0, move.emittedTicks)
        assertFalse(move.isDragging)

        val up = tracker.onUp()
        assertNull(up.releasedButton)
        assertFalse(up.wasDragging)
    }

    @Test
    fun test_configurable_detents_per_rev() {
        val tracker = ClickWheelTracker(detentsPerRev = 36) // 10° per tick
        val (sx, sy) = polar(0.0)
        tracker.onDown(sx, sy, outerRadius)
        val (ex, ey) = polar(35.0)
        val move = tracker.onMove(ex, ey, outerRadius)
        assertEquals(3, move.emittedTicks)
        assertEquals(35.0, move.cumulativeDeltaDegrees, 1e-6)
    }
}
