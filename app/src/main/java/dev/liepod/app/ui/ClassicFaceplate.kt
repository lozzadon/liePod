package dev.liepod.app.ui

import android.view.Surface
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import dev.liepod.app.settings.FaceplateTheme

/**
 * Full-screen Classic 6G anodized aluminum faceplate (`Silver` / `Black`)
 * featuring a top-edge Hold switch (orange backing when locked), status/drawer
 * trigger, recessed 4:3 [LcdViewport], and centered [ClickWheel].
 */
@Composable
fun ClassicFaceplate(
    faceplate: FaceplateTheme,
    holdLocked: Boolean,
    isReadyToBoot: Boolean,
    hasOsos: Boolean,
    hasBaseDisk: Boolean,
    statusLabel: String,
    statusIsError: Boolean,
    statusIsRunning: Boolean,
    bootError: String?,
    detentsPerRev: Int,
    hapticsEnabled: Boolean,
    clickSoundEnabled: Boolean,
    onToggleHold: () -> Unit,
    onOpenDrawer: () -> Unit,
    onSurfaceAvailable: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onWheelScroll: (Int) -> Unit,
    onButtonEvent: (Int, Boolean) -> Unit,
    onPlayClickSound: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = if (faceplate == FaceplateTheme.SILVER) {
        FaceplatePalette(
            shellTop = Color(0xFFE7EAEE),
            shellMid = Color(0xFFD4D9E0),
            shellBottom = Color(0xFFC1C7D0),
            brushHighlight = Color(0x12FFFFFF),
            brushShadow = Color(0x0E000000),
            textPrimary = Color(0xFF2B3139),
            textSecondary = Color(0xFF565E68),
            chipBg = Color(0x1F000000),
            chipBorder = Color(0x2A000000),
            edgeRim = Color(0xFF9EA5AF),
        )
    } else {
        FaceplatePalette(
            shellTop = Color(0xFF2E323A),
            shellMid = Color(0xFF202329),
            shellBottom = Color(0xFF14161A),
            brushHighlight = Color(0x0EFFFFFF),
            brushShadow = Color(0x1A000000),
            textPrimary = Color(0xFFEAECEF),
            textSecondary = Color(0xFF9DA5B0),
            chipBg = Color(0x24FFFFFF),
            chipBorder = Color(0x2EFFFFFF),
            edgeRim = Color(0xFF3A3F48),
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(palette.shellTop, palette.shellMid, palette.shellBottom),
                ),
            ),
    ) {
        // Subtle machined horizontal anodized aluminum brushing.
        Canvas(modifier = Modifier.fillMaxSize()) {
            val stepPx = 3.dp.toPx()
            var y = 0f
            var index = 0
            while (y < size.height) {
                val color = if (index % 2 == 0) palette.brushHighlight else palette.brushShadow
                drawLine(
                    color = color,
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = 1f,
                )
                y += stepPx
                index += 1
            }

            // Soft diagonal specular sheen mimicking anodized aluminum.
            drawRect(
                brush = Brush.linearGradient(
                    colors = listOf(
                        Color.White.copy(alpha = if (faceplate == FaceplateTheme.SILVER) 0.22f else 0.06f),
                        Color.Transparent,
                        Color.Black.copy(alpha = if (faceplate == FaceplateTheme.SILVER) 0.06f else 0.20f),
                    ),
                    start = Offset(0f, 0f),
                    end = Offset(size.width, size.height),
                ),
            )
        }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .padding(horizontal = 20.dp, vertical = 14.dp),
        ) {
            val availableHeight = maxHeight
            val availableWidth = maxWidth
            val estScreenHeight = (availableWidth * 0.75f) + 14.dp
            val remainingForWheel = (availableHeight - estScreenHeight - 104.dp).coerceAtLeast(168.dp)
            val wheelSize = min(availableWidth * 0.76f, remainingForWheel).coerceIn(168.dp, 296.dp)

            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                // Top edge hardware bar: Hold switch + wordmark + setup/diagnostics trigger.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    HoldSwitchControl(
                        locked = holdLocked,
                        faceplate = faceplate,
                        textColor = palette.textPrimary,
                        onToggle = onToggleHold,
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(palette.chipBg)
                                .border(0.75.dp, palette.chipBorder, RoundedCornerShape(999.dp))
                                .clickable(onClick = onOpenDrawer)
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(
                                            when {
                                                statusIsError -> Color(0xFFD93829)
                                                statusIsRunning -> Color(0xFF28A745)
                                                else -> Color(0xFFE09F1F)
                                            },
                                        ),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = statusLabel,
                                    color = palette.textPrimary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(palette.chipBg)
                                .border(0.75.dp, palette.chipBorder, CircleShape)
                                .clickable(onClick = onOpenDrawer)
                                .semantics {
                                    role = Role.Button
                                    contentDescription = "Open setup and diagnostics drawer"
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            MenuSlidersIcon(color = palette.textPrimary)
                        }
                    }
                }

                // Upper-middle: Classic 4:3 recessed display bezel.
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    LcdViewport(
                        faceplate = faceplate,
                        isReadyToBoot = isReadyToBoot,
                        hasOsos = hasOsos,
                        hasBaseDisk = hasBaseDisk,
                        holdLocked = holdLocked,
                        statusLabel = statusLabel,
                        bootError = bootError,
                        onSurfaceAvailable = onSurfaceAvailable,
                        onSurfaceDestroyed = onSurfaceDestroyed,
                        onOpenSetup = onOpenDrawer,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "liePod",
                        color = palette.textSecondary.copy(alpha = 0.72f),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 1.6.sp,
                    )
                }

                // Lower half: tactile Classic clickwheel.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    ClickWheel(
                        faceplate = faceplate,
                        detentsPerRev = detentsPerRev,
                        hapticsEnabled = hapticsEnabled,
                        clickSoundEnabled = clickSoundEnabled,
                        onWheelScroll = onWheelScroll,
                        onButtonEvent = onButtonEvent,
                        onPlayClickSound = onPlayClickSound,
                        wheelSize = wheelSize,
                    )
                }
            }
        }
    }
}

@Composable
private fun HoldSwitchControl(
    locked: Boolean,
    faceplate: FaceplateTheme,
    textColor: Color,
    onToggle: () -> Unit,
) {
    val thumbOffset by animateDpAsState(
        targetValue = if (locked) 24.dp else 2.dp,
        label = "holdSwitchThumb",
    )
    val slotBackground = if (locked) {
        Color(0xFFFF6A00)
    } else if (faceplate == FaceplateTheme.SILVER) {
        Color(0xFF9EA4AD)
    } else {
        Color(0xFF0E1013)
    }

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onToggle)
            .semantics {
                role = Role.Switch
                contentDescription = if (locked) "Hold switch locked" else "Hold switch unlocked"
            }
            .padding(vertical = 4.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .width(50.dp)
                .height(20.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(slotBackground)
                .border(
                    width = 1.dp,
                    color = if (locked) Color(0xFFC44D00) else Color(0x55000000),
                    shape = RoundedCornerShape(10.dp),
                ),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .offset(x = thumbOffset)
                    .width(24.dp)
                    .height(16.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(
                        Brush.verticalGradient(
                            colors = if (faceplate == FaceplateTheme.SILVER) {
                                listOf(Color(0xFFF4F6F8), Color(0xFFBFC5CE))
                            } else {
                                listOf(Color(0xFF565C66), Color(0xFF2B2F36))
                            },
                        ),
                    )
                    .border(0.75.dp, Color(0x55000000), RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    repeat(3) {
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(8.dp)
                                .background(Color(0x44000000)),
                        )
                    }
                }
            }
        }
        Text(
            text = "HOLD",
            color = if (locked) Color(0xFFD95800) else textColor.copy(alpha = 0.78f),
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.8.sp,
        )
    }
}

@Composable
private fun MenuSlidersIcon(color: Color) {
    Canvas(modifier = Modifier.size(18.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 1.8.dp.toPx()
        drawLine(color, Offset(w * 0.14f, h * 0.28f), Offset(w * 0.86f, h * 0.28f), stroke, StrokeCap.Round)
        drawLine(color, Offset(w * 0.14f, h * 0.50f), Offset(w * 0.86f, h * 0.50f), stroke, StrokeCap.Round)
        drawLine(color, Offset(w * 0.14f, h * 0.72f), Offset(w * 0.86f, h * 0.72f), stroke, StrokeCap.Round)
        drawCircle(color, radius = 2.2.dp.toPx(), center = Offset(w * 0.34f, h * 0.28f))
        drawCircle(color, radius = 2.2.dp.toPx(), center = Offset(w * 0.66f, h * 0.50f))
        drawCircle(color, radius = 2.2.dp.toPx(), center = Offset(w * 0.44f, h * 0.72f))
    }
}

private data class FaceplatePalette(
    val shellTop: Color,
    val shellMid: Color,
    val shellBottom: Color,
    val brushHighlight: Color,
    val brushShadow: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val chipBg: Color,
    val chipBorder: Color,
    val edgeRim: Color,
)
