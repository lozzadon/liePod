package dev.liepod.app.ui

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

enum class WheelButton {
    MENU,
    PLAY_PAUSE,
    PREV,
    NEXT,
    SELECT,
}

enum class HitZone {
    OUTSIDE,
    RING,
    CENTER,
}

data class WheelDownEvent(
    val hitZone: HitZone,
    val pressedButton: WheelButton?,
)

data class WheelMoveEvent(
    val deltaDegrees: Double,
    val cumulativeDeltaDegrees: Double,
    val emittedTicks: Int,
    val isDragging: Boolean,
    val cancelledButton: WheelButton?,
)

data class WheelUpEvent(
    val releasedButton: WheelButton?,
    val wasDragging: Boolean,
)

/**
 * Pure-Kotlin clickwheel geometry and angle-unwrap math (zero Android imports).
 *
 * Screen coordinate convention: `+x` is right, `+y` is down.
 * `atan2(dy, dx)` yields:
 * - `0°` at 3 o'clock (`NEXT`)
 * - `+90°` at 6 o'clock (`PLAY_PAUSE`)
 * - `±180°` at 9 o'clock (`PREV`)
 * - `-90°` at 12 o'clock (`MENU`)
 *
 * Clockwise movement increases the angle (`+170° -> -170°` unwraps to `+20°`).
 */
object ClickWheelMath {
    const val DEFAULT_CENTER_RATIO = 0.36
    const val DEFAULT_DETENTS_PER_REV = 24
    const val DEFAULT_DRAG_THRESHOLD_DEG = 10.0
    const val DEAD_CORE_RATIO = 0.08

    fun angleRadians(dx: Double, dy: Double): Double = atan2(dy, dx)

    fun angleDegrees(dx: Double, dy: Double): Double = Math.toDegrees(angleRadians(dx, dy))

    fun unwrapDeltaRadians(prevRad: Double, currRad: Double): Double {
        var delta = currRad - prevRad
        while (delta <= -PI) delta += 2.0 * PI
        while (delta > PI) delta -= 2.0 * PI
        return delta
    }

    fun unwrapDeltaDegrees(prevDeg: Double, currDeg: Double): Double {
        var delta = currDeg - prevDeg
        while (delta <= -180.0) delta += 360.0
        while (delta > 180.0) delta -= 360.0
        return delta
    }

    fun classifyHitZone(
        dx: Double,
        dy: Double,
        outerRadius: Double,
        centerRatio: Double = DEFAULT_CENTER_RATIO,
    ): HitZone {
        if (!dx.isFinite() || !dy.isFinite() || !outerRadius.isFinite() || outerRadius <= 0.0) {
            return HitZone.OUTSIDE
        }
        val dist = hypot(dx, dy)
        val centerRadius = outerRadius * centerRatio.coerceIn(0.05, 0.9)
        return when {
            dist <= centerRadius -> HitZone.CENTER
            dist <= outerRadius -> HitZone.RING
            else -> HitZone.OUTSIDE
        }
    }

    fun classifyQuadrant(angleDeg: Double): WheelButton {
        val norm = normalizeAngleDegrees(angleDeg)
        return when {
            norm in -135.0..-45.0 -> WheelButton.MENU
            norm in -45.0..45.0 -> WheelButton.NEXT
            norm in 45.0..135.0 -> WheelButton.PLAY_PAUSE
            else -> WheelButton.PREV
        }
    }

    private fun normalizeAngleDegrees(angleDeg: Double): Double {
        var norm = angleDeg % 360.0
        if (norm <= -180.0) norm += 360.0
        if (norm > 180.0) norm -= 360.0
        return norm
    }
}

/**
 * Tracks a single clickwheel pointer gesture with `-π <-> +π` seam unwrapping,
 * detent tick accumulation, and drag lockout suppressing stray quadrant presses.
 */
class ClickWheelTracker(
    detentsPerRev: Int = ClickWheelMath.DEFAULT_DETENTS_PER_REV,
    private val centerRatio: Double = ClickWheelMath.DEFAULT_CENTER_RATIO,
    private val dragThresholdDeg: Double = ClickWheelMath.DEFAULT_DRAG_THRESHOLD_DEG,
) {
    var detentsPerRev: Int = detentsPerRev.coerceIn(1, 120)
        set(value) {
            field = value.coerceIn(1, 120)
        }

    private var activeZone: HitZone = HitZone.OUTSIDE
    private var candidateButton: WheelButton? = null
    private var lastAngleDeg: Double = 0.0
    private var cumulativeDeltaDeg: Double = 0.0
    private var totalAbsDeltaDeg: Double = 0.0
    private var accumulatedTickDeg: Double = 0.0
    private var isDragging: Boolean = false

    fun onDown(dx: Double, dy: Double, outerRadius: Double): WheelDownEvent {
        reset()
        val zone = ClickWheelMath.classifyHitZone(dx, dy, outerRadius, centerRatio)
        activeZone = zone
        return when (zone) {
            HitZone.CENTER -> {
                candidateButton = WheelButton.SELECT
                WheelDownEvent(hitZone = zone, pressedButton = WheelButton.SELECT)
            }
            HitZone.RING -> {
                val angleDeg = ClickWheelMath.angleDegrees(dx, dy)
                lastAngleDeg = angleDeg
                val button = ClickWheelMath.classifyQuadrant(angleDeg)
                candidateButton = button
                WheelDownEvent(hitZone = zone, pressedButton = button)
            }
            HitZone.OUTSIDE -> {
                WheelDownEvent(hitZone = zone, pressedButton = null)
            }
        }
    }

    fun onMove(dx: Double, dy: Double, outerRadius: Double): WheelMoveEvent {
        if (activeZone != HitZone.RING || !dx.isFinite() || !dy.isFinite() || outerRadius <= 0.0) {
            return WheelMoveEvent(
                deltaDegrees = 0.0,
                cumulativeDeltaDegrees = cumulativeDeltaDeg,
                emittedTicks = 0,
                isDragging = isDragging,
                cancelledButton = null,
            )
        }

        // Ignore angle jitter if the finger slides across the exact wheel center.
        val dist = hypot(dx, dy)
        if (dist < outerRadius * ClickWheelMath.DEAD_CORE_RATIO) {
            return WheelMoveEvent(
                deltaDegrees = 0.0,
                cumulativeDeltaDegrees = cumulativeDeltaDeg,
                emittedTicks = 0,
                isDragging = isDragging,
                cancelledButton = null,
            )
        }

        val currAngleDeg = ClickWheelMath.angleDegrees(dx, dy)
        val deltaDeg = ClickWheelMath.unwrapDeltaDegrees(lastAngleDeg, currAngleDeg)
        lastAngleDeg = currAngleDeg
        cumulativeDeltaDeg += deltaDeg
        totalAbsDeltaDeg += abs(deltaDeg)
        accumulatedTickDeg += deltaDeg

        var cancelledButton: WheelButton? = null
        if (!isDragging && totalAbsDeltaDeg >= dragThresholdDeg) {
            isDragging = true
            cancelledButton = candidateButton
            candidateButton = null
        }

        var ticks = 0
        if (isDragging) {
            val stepDeg = 360.0 / detentsPerRev.toDouble()
            while (accumulatedTickDeg >= stepDeg) {
                ticks += 1
                accumulatedTickDeg -= stepDeg
            }
            while (accumulatedTickDeg <= -stepDeg) {
                ticks -= 1
                accumulatedTickDeg += stepDeg
            }
        }

        return WheelMoveEvent(
            deltaDegrees = deltaDeg,
            cumulativeDeltaDegrees = cumulativeDeltaDeg,
            emittedTicks = ticks,
            isDragging = isDragging,
            cancelledButton = cancelledButton,
        )
    }

    fun onUp(): WheelUpEvent {
        val result = WheelUpEvent(
            releasedButton = if (isDragging) null else candidateButton,
            wasDragging = isDragging,
        )
        reset()
        return result
    }

    fun reset() {
        activeZone = HitZone.OUTSIDE
        candidateButton = null
        lastAngleDeg = 0.0
        cumulativeDeltaDeg = 0.0
        totalAbsDeltaDeg = 0.0
        accumulatedTickDeg = 0.0
        isDragging = false
    }
}
