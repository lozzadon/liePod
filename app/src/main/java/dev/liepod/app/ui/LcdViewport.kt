package dev.liepod.app.ui

import android.graphics.PixelFormat
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.liepod.app.settings.FaceplateTheme

/**
 * Recessed 4:3 (`320:240`) Classic 6G LCD viewport hosting a [SurfaceView].
 * Shows a clean Classic-inspired setup or error overlay when artifacts are
 * missing/invalid or emulation fails to start.
 */
@Composable
fun LcdViewport(
    faceplate: FaceplateTheme,
    isReadyToBoot: Boolean,
    hasOsos: Boolean,
    hasBaseDisk: Boolean,
    holdLocked: Boolean,
    statusLabel: String,
    bootError: String?,
    onSurfaceAvailable: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onOpenSetup: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentOnSurfaceAvailable by rememberUpdatedState(onSurfaceAvailable)
    val currentOnSurfaceDestroyed by rememberUpdatedState(onSurfaceDestroyed)

    var surfaceViewRef by remember { mutableStateOf<SurfaceView?>(null) }
    val callback = remember {
        object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                holder.surface?.let { surface ->
                    if (surface.isValid) {
                        currentOnSurfaceAvailable(surface)
                    }
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                holder.surface?.let { surface ->
                    if (surface.isValid) {
                        currentOnSurfaceAvailable(surface)
                    }
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                currentOnSurfaceDestroyed()
            }
        }
    }

    DisposableEffect(surfaceViewRef) {
        onDispose {
            surfaceViewRef?.holder?.removeCallback(callback)
        }
    }

    val outerBezelBorder = if (faceplate == FaceplateTheme.SILVER) {
        Color(0xFF9EA4AC)
    } else {
        Color(0xFF0A0C0F)
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(4f / 3f)
            .clip(RoundedCornerShape(12.dp))
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFF17191D), Color(0xFF08090B)),
                ),
            )
            .border(1.5.dp, outerBezelBorder, RoundedCornerShape(12.dp))
            .padding(7.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(6.dp))
                .background(Color.Black),
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    SurfaceView(context).apply {
                        holder.setFormat(PixelFormat.RGB_565)
                        holder.addCallback(callback)
                        surfaceViewRef = this
                    }
                },
                update = { view ->
                    if (surfaceViewRef !== view) {
                        surfaceViewRef?.holder?.removeCallback(callback)
                        view.holder.addCallback(callback)
                        surfaceViewRef = view
                    }
                },
            )

            if (!isReadyToBoot || bootError != null) {
                ClassicLcdOverlay(
                    hasOsos = hasOsos,
                    hasBaseDisk = hasBaseDisk,
                    holdLocked = holdLocked,
                    statusLabel = statusLabel,
                    bootError = bootError,
                    onOpenSetup = onOpenSetup,
                )
            }
        }
    }
}

@Composable
private fun ClassicLcdOverlay(
    hasOsos: Boolean,
    hasBaseDisk: Boolean,
    holdLocked: Boolean,
    statusLabel: String,
    bootError: String?,
    onOpenSetup: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFFF3F6FA), Color(0xFFE1E8F0)),
                ),
            ),
    ) {
        // Classic 6G light metallic status bar.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color(0xFFDCE3EB), Color(0xFFBDC7D3)),
                    ),
                )
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "liePod",
                color = Color(0xFF1F2730),
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (holdLocked) {
                    Text(
                        text = "HOLD",
                        color = Color(0xFFCC4E00),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(3.dp))
                            .background(Color(0xFFFFD6BA))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = statusLabel,
                    color = Color(0xFF394552),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(Color(0xFF9AA5B2)),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    text = if (bootError != null) "Boot Error" else "Classic 6G Setup Required",
                    color = Color(0xFF161C24),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (bootError != null) {
                    Text(
                        text = bootError,
                        color = Color(0xFF8C1D18),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 14.sp,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Text(
                        text = "Import your own decrypted firmware and disk image to boot retailOS.",
                        color = Color(0xFF425060),
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                    )
                    Spacer(Modifier.height(2.dp))
                    ArtifactCheckRow(label = "osos_decrypted.bin", ready = hasOsos, onClick = onOpenSetup)
                    ArtifactCheckRow(label = "base_disk.img / .ipsw", ready = hasBaseDisk, onClick = onOpenSetup)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                Button(
                    onClick = onOpenSetup,
                    shape = RoundedCornerShape(6.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF2871C2),
                        contentColor = Color.White,
                    ),
                    modifier = Modifier.height(34.dp),
                ) {
                    Text(
                        text = if (bootError != null) "Setup & Logs" else "Open Setup",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun ArtifactCheckRow(
    label: String,
    ready: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .background(if (ready) Color(0xFFD9EFE0) else Color(0xFFF3E2E2))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (ready) Color(0xFF1F7A3E) else Color(0xFFB3261E)),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                color = Color(0xFF1B2430),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
            )
        }
        Text(
            text = if (ready) "READY" else "MISSING",
            color = if (ready) Color(0xFF176030) else Color(0xFF8C1D18),
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}
