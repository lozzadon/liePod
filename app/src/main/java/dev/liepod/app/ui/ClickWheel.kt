package dev.liepod.app.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.liepod.app.emu.IpodButtons
import dev.liepod.app.settings.FaceplateTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

private fun WheelButton.toIpodButtonId(): Int = when (this) {
    WheelButton.MENU -> IpodButtons.MENU
    WheelButton.PLAY_PAUSE -> IpodButtons.PLAY_PAUSE
    WheelButton.PREV -> IpodButtons.PREV
    WheelButton.NEXT -> IpodButtons.NEXT
    WheelButton.SELECT -> IpodButtons.SELECT
}

private const val QUADRANT_HOLD_COMMIT_MS = 160L
private const val TAP_PULSE_DURATION_MS = 60L

/**
 * Tactile Classic 6G clickwheel rendered with Compose Canvas gradients and
 * vector transport glyphs (no external textures, fonts, or copyrighted logos).
 */
@Composable
fun ClickWheel(
    faceplate: FaceplateTheme,
    detentsPerRev: Int,
    hapticsEnabled: Boolean,
    clickSoundEnabled: Boolean,
    onWheelScroll: (Int) -> Unit,
    onButtonEvent: (Int, Boolean) -> Unit,
    onPlayClickSound: () -> Unit,
    modifier: Modifier = Modifier,
    wheelSize: Dp = 256.dp,
) {
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val tracker = remember { ClickWheelTracker(detentsPerRev = detentsPerRev) }

    LaunchedEffect(detentsPerRev) {
        tracker.detentsPerRev = detentsPerRev
    }

    val currentHaptics by rememberUpdatedState(hapticsEnabled)
    val currentClickSound by rememberUpdatedState(clickSoundEnabled)
    val currentOnWheelScroll by rememberUpdatedState(onWheelScroll)
    val currentOnButtonEvent by rememberUpdatedState(onButtonEvent)
    val currentOnPlayClick by rememberUpdatedState(onPlayClickSound)

    var activeButton by remember { mutableStateOf<WheelButton?>(null) }
    var committedButton by remember { mutableStateOf<WheelButton?>(null) }
    var holdCommitJob by remember { mutableStateOf<Job?>(null) }
    var tapReleaseJob by remember { mutableStateOf<Job?>(null) }
    var pendingTapButtonId by remember { mutableStateOf<Int?>(null) }

    fun flushPendingTapRelease() {
        tapReleaseJob?.cancel()
        tapReleaseJob = null
        val pending = pendingTapButtonId
        if (pending != null) {
            pendingTapButtonId = null
            currentOnButtonEvent(pending, false)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            holdCommitJob?.cancel()
            holdCommitJob = null
            flushPendingTapRelease()
            committedButton?.let { btn ->
                committedButton = null
                currentOnButtonEvent(btn.toIpodButtonId(), false)
            }
            tracker.reset()
        }
    }

    fun emitTickFeedback() {
        if (currentHaptics) {
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        if (currentClickSound) {
            currentOnPlayClick()
        }
    }

    val palette = if (faceplate == FaceplateTheme.SILVER) {
        WheelPalette(
            outerRim = Color(0xFFA8ADB4),
            ringTop = Color(0xFFF6F7F9),
            ringMid = Color(0xFFECEEF2),
            ringBottom = Color(0xFFDDE0E6),
            ringPressedOverlay = Color(0x18000000),
            innerBevel = Color(0xFFB5BAC2),
            centerTop = Color(0xFFD6DAE0),
            centerBottom = Color(0xFFC0C5CD),
            centerPressedTop = Color(0xFFB4B9C1),
            centerPressedBottom = Color(0xFF9EA4AD),
            glyph = Color(0xFF6A7078),
            glyphPressed = Color(0xFF2F343A),
            dropShadow = Color(0x28000000),
        )
    } else {
        WheelPalette(
            outerRim = Color(0xFF0A0B0D),
            ringTop = Color(0xFF2B2F36),
            ringMid = Color(0xFF22252B),
            ringBottom = Color(0xFF17191E),
            ringPressedOverlay = Color(0x24FFFFFF),
            innerBevel = Color(0xFF0E1013),
            centerTop = Color(0xFF3E434D),
            centerBottom = Color(0xFF252930),
            centerPressedTop = Color(0xFF2B2F37),
            centerPressedBottom = Color(0xFF1A1D22),
            glyph = Color(0xFFD3D8E0),
            glyphPressed = Color(0xFFFFFFFF),
            dropShadow = Color(0x66000000),
        )
    }

    Box(
        modifier = modifier
            .size(wheelSize)
            .semantics { contentDescription = "liePod click wheel" }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val cx = size.width / 2.0
                    val cy = size.height / 2.0
                    val outerRadius = minOf(size.width, size.height) / 2.0
                    val pointerId = down.id

                    val downEvent = tracker.onDown(
                        dx = down.position.x - cx,
                        dy = down.position.y - cy,
                        outerRadius = outerRadius,
                    )
                    if (downEvent.hitZone == HitZone.OUTSIDE) {
                        return@awaitEachGesture
                    }
                    down.consume()

                    flushPendingTapRelease()
                    holdCommitJob?.cancel()
                    holdCommitJob = null

                    val pressed = downEvent.pressedButton
                    activeButton = pressed
                    if (pressed == WheelButton.SELECT) {
                        committedButton = WheelButton.SELECT
                        currentOnButtonEvent(IpodButtons.SELECT, true)
                        emitTickFeedback()
                    } else if (pressed != null) {
                        // Delay quadrant press so starting a scroll on MENU/NEXT/PREV/PLAY
                        // never fires a stray button press into the guest OS, while holding
                        // still triggers authentic long-press behavior.
                        holdCommitJob = scope.launch {
                            delay(QUADRANT_HOLD_COMMIT_MS)
                            if (activeButton == pressed && committedButton == null) {
                                committedButton = pressed
                                currentOnButtonEvent(pressed.toIpodButtonId(), true)
                                emitTickFeedback()
                            }
                        }
                    }

                    var endedCleanly = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                            if (!change.pressed) {
                                change.consume()
                                endedCleanly = true
                                break
                            }
                            change.consume()

                            val moveEvent = tracker.onMove(
                                dx = change.position.x - cx,
                                dy = change.position.y - cy,
                                outerRadius = outerRadius,
                            )

                            if (moveEvent.cancelledButton != null) {
                                holdCommitJob?.cancel()
                                holdCommitJob = null
                                activeButton = null
                                committedButton?.let { btn ->
                                    if (btn != WheelButton.SELECT) {
                                        currentOnButtonEvent(btn.toIpodButtonId(), false)
                                        committedButton = null
                                    }
                                }
                            }

                            if (moveEvent.emittedTicks != 0) {
                                currentOnWheelScroll(moveEvent.emittedTicks)
                                repeat(abs(moveEvent.emittedTicks).coerceAtMost(3)) {
                                    emitTickFeedback()
                                }
                            }
                        }
                    } finally {
                        holdCommitJob?.cancel()
                        holdCommitJob = null
                        val upEvent = tracker.onUp()
                        val alreadyCommitted = committedButton
                        activeButton = null
                        committedButton = null

                        if (alreadyCommitted != null) {
                            currentOnButtonEvent(alreadyCommitted.toIpodButtonId(), false)
                        } else if (endedCleanly && !upEvent.wasDragging && upEvent.releasedButton != null) {
                            val btnId = upEvent.releasedButton.toIpodButtonId()
                            pendingTapButtonId = btnId
                            currentOnButtonEvent(btnId, true)
                            emitTickFeedback()
                            tapReleaseJob = scope.launch {
                                delay(TAP_PULSE_DURATION_MS)
                                if (pendingTapButtonId == btnId) {
                                    pendingTapButtonId = null
                                    tapReleaseJob = null
                                    currentOnButtonEvent(btnId, false)
                                }
                            }
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val radius = size.minDimension / 2f
            val center = Offset(size.width / 2f, size.height / 2f)
            val centerRadius = radius * ClickWheelMath.DEFAULT_CENTER_RATIO.toFloat()

            // Subtle outer recess shadow.
            drawCircle(
                color = palette.dropShadow,
                radius = radius,
                center = center.copy(y = center.y + 2.dp.toPx()),
            )

            // Outer metallic wheel ring.
            drawCircle(
                brush = Brush.verticalGradient(
                    colors = listOf(palette.ringTop, palette.ringMid, palette.ringBottom),
                    startY = center.y - radius,
                    endY = center.y + radius,
                ),
                radius = radius - 1.dp.toPx(),
                center = center,
            )

            // Highlight active quadrant when touched/held.
            val active = activeButton
            if (active != null && active != WheelButton.SELECT) {
                val startAngle = when (active) {
                    WheelButton.MENU -> 225f
                    WheelButton.NEXT -> -45f
                    WheelButton.PLAY_PAUSE -> 45f
                    WheelButton.PREV -> 135f
                    WheelButton.SELECT -> 0f
                }
                drawArc(
                    color = palette.ringPressedOverlay,
                    startAngle = startAngle,
                    sweepAngle = 90f,
                    useCenter = true,
                    topLeft = Offset(center.x - radius, center.y - radius),
                    size = Size(radius * 2f, radius * 2f),
                )
            }

            // Crisp outer chamfer border.
            drawCircle(
                color = palette.outerRim,
                radius = radius - 1.dp.toPx(),
                center = center,
                style = Stroke(width = 1.25.dp.toPx()),
            )

            // Subtle inner bevel ring around center button.
            drawCircle(
                color = palette.innerBevel,
                radius = centerRadius + 1.dp.toPx(),
                center = center,
                style = Stroke(width = 1.25.dp.toPx()),
            )

            // Center SELECT button.
            val selectPressed = activeButton == WheelButton.SELECT
            drawCircle(
                brush = Brush.verticalGradient(
                    colors = if (selectPressed) {
                        listOf(palette.centerPressedTop, palette.centerPressedBottom)
                    } else {
                        listOf(palette.centerTop, palette.centerBottom)
                    },
                    startY = center.y - centerRadius,
                    endY = center.y + centerRadius,
                ),
                radius = centerRadius,
                center = center,
            )

            // Soft top specular arc inside center button.
            drawCircle(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color.White.copy(alpha = if (faceplate == FaceplateTheme.SILVER) 0.42f else 0.14f),
                        Color.Transparent,
                    ),
                    startY = center.y - centerRadius,
                    endY = center.y,
                ),
                radius = centerRadius - 1.dp.toPx(),
                center = center,
            )

            // Transport glyphs at 3, 6, and 9 o'clock.
            val glyphOffset = radius * 0.69f
            val glyphSize = radius * 0.085f
            drawPrevGlyph(
                center = Offset(center.x - glyphOffset, center.y),
                unit = glyphSize,
                color = if (activeButton == WheelButton.PREV) palette.glyphPressed else palette.glyph,
            )
            drawNextGlyph(
                center = Offset(center.x + glyphOffset, center.y),
                unit = glyphSize,
                color = if (activeButton == WheelButton.NEXT) palette.glyphPressed else palette.glyph,
            )
            drawPlayPauseGlyph(
                center = Offset(center.x, center.y + glyphOffset),
                unit = glyphSize,
                color = if (activeButton == WheelButton.PLAY_PAUSE) palette.glyphPressed else palette.glyph,
            )
        }

        // Crisp MENU label centered in top quadrant.
        Box(
            modifier = Modifier
                .fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            val menuOffsetY = wheelSize * 0.105f
            Text(
                text = "MENU",
                color = if (activeButton == WheelButton.MENU) palette.glyphPressed else palette.glyph,
                fontSize = (wheelSize.value * 0.056f).coerceIn(11f, 16f).sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.2.sp,
                modifier = Modifier.padding(top = menuOffsetY),
            )
        }
    }
}

private data class WheelPalette(
    val outerRim: Color,
    val ringTop: Color,
    val ringMid: Color,
    val ringBottom: Color,
    val ringPressedOverlay: Color,
    val innerBevel: Color,
    val centerTop: Color,
    val centerBottom: Color,
    val centerPressedTop: Color,
    val centerPressedBottom: Color,
    val glyph: Color,
    val glyphPressed: Color,
    val dropShadow: Color,
)

private fun DrawScope.drawPrevGlyph(center: Offset, unit: Float, color: Color) {
    val barW = unit * 0.30f
    val h = unit * 1.15f
    val triW = unit * 0.85f
    val startX = center.x - (barW + 2f * triW) / 2f

    drawRoundRect(
        color = color,
        topLeft = Offset(startX, center.y - h / 2f),
        size = Size(barW, h),
        cornerRadius = CornerRadius(unit * 0.08f),
    )
    drawLeftTriangle(Offset(startX + barW + triW * 0.05f, center.y), triW, h, color)
    drawLeftTriangle(Offset(startX + barW + triW * 1.05f, center.y), triW, h, color)
}

private fun DrawScope.drawNextGlyph(center: Offset, unit: Float, color: Color) {
    val barW = unit * 0.30f
    val h = unit * 1.15f
    val triW = unit * 0.85f
    val startX = center.x - (barW + 2f * triW) / 2f

    drawRightTriangle(Offset(startX, center.y), triW, h, color)
    drawRightTriangle(Offset(startX + triW * 0.98f, center.y), triW, h, color)
    drawRoundRect(
        color = color,
        topLeft = Offset(startX + triW * 1.98f, center.y - h / 2f),
        size = Size(barW, h),
        cornerRadius = CornerRadius(unit * 0.08f),
    )
}

private fun DrawScope.drawPlayPauseGlyph(center: Offset, unit: Float, color: Color) {
    val h = unit * 1.18f
    val triW = unit * 0.95f
    val gap = unit * 0.38f
    val barW = unit * 0.30f
    val barGap = unit * 0.24f
    val totalW = triW + gap + barW * 2f + barGap
    val startX = center.x - totalW / 2f

    drawRightTriangle(Offset(startX, center.y), triW, h, color)
    drawRoundRect(
        color = color,
        topLeft = Offset(startX + triW + gap, center.y - h / 2f),
        size = Size(barW, h),
        cornerRadius = CornerRadius(unit * 0.08f),
    )
    drawRoundRect(
        color = color,
        topLeft = Offset(startX + triW + gap + barW + barGap, center.y - h / 2f),
        size = Size(barW, h),
        cornerRadius = CornerRadius(unit * 0.08f),
    )
}

private fun DrawScope.drawLeftTriangle(leftTip: Offset, width: Float, height: Float, color: Color) {
    val path = Path().apply {
        moveTo(leftTip.x, leftTip.y)
        lineTo(leftTip.x + width, leftTip.y - height / 2f)
        lineTo(leftTip.x + width, leftTip.y + height / 2f)
        close()
    }
    drawPath(path, color = color)
}

private fun DrawScope.drawRightTriangle(leftBase: Offset, width: Float, height: Float, color: Color) {
    val path = Path().apply {
        moveTo(leftBase.x, leftBase.y - height / 2f)
        lineTo(leftBase.x + width, leftBase.y)
        lineTo(leftBase.x, leftBase.y + height / 2f)
        close()
    }
    drawPath(path, color = color)
}
