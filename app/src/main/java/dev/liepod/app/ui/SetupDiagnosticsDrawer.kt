package dev.liepod.app.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.liepod.app.emu.CoreConfig
import dev.liepod.app.emu.PmuCharger
import dev.liepod.app.emu.TraceFlags
import dev.liepod.app.importer.ArtifactManifest
import dev.liepod.app.settings.EmulatorPreferences
import dev.liepod.app.settings.FaceplateTheme
import dev.liepod.app.settings.Sm1ProfileMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

private const val LOG_POLL_INTERVAL_MS = 500L
private const val MAX_LOG_CHARS = 96 * 1024

data class DrawerStatusMessage(
    val text: String,
    val isError: Boolean = false,
    val isWarning: Boolean = false,
)

private val SheetBg = Color(0xFF15181E)
private val CardBg = Color(0xFF1D222B)
private val CardBorder = Color(0xFF2D3440)
private val AccentBlue = Color(0xFF4C95EB)
private val TextLight = Color(0xFFECEFF4)
private val TextMuted = Color(0xFF9AA3B2)
private val OkBg = Color(0xFF183626)
private val OkFg = Color(0xFF6DD496)
private val WarnBg = Color(0xFF3A2B12)
private val WarnFg = Color(0xFFF5B853)
private val ErrBg = Color(0xFF3D1A1B)
private val ErrFg = Color(0xFFF28B82)

/**
 * Setup, settings, advanced Classic 6G flags, live log console, and lifecycle
 * control sheet (`ModalBottomSheet`).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SetupDiagnosticsDrawer(
    isOpen: Boolean,
    manifest: ArtifactManifest,
    prefs: EmulatorPreferences,
    isBusy: Boolean,
    busyLabel: String?,
    statusMessage: DrawerStatusMessage?,
    logBuffer: String,
    onAppendLogs: (String) -> Unit,
    onClearLogs: () -> Unit,
    onDrainLogs: () -> String,
    onDismiss: () -> Unit,
    onImportOsos: (Uri) -> Unit,
    onImportDiskImage: (Uri) -> Unit,
    onImportIpsw: (Uri) -> Unit,
    onUpdatePrefs: ((EmulatorPreferences) -> EmulatorPreferences) -> Unit,
    onResetFlagsToDefaults: () -> Unit,
    onResetState: () -> Unit,
    onRestartEmulator: () -> Unit,
) {
    if (!isOpen) return

    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var advancedExpanded by remember { mutableStateOf(false) }
    var showResetConfirm by remember { mutableStateOf(false) }

    val ososPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportOsos(uri)
    }
    val diskPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportDiskImage(uri)
    }
    val ipswPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportIpsw(uri)
    }

    // Poll :emu stderr/semihosting logs every 500 ms only while the sheet is open.
    LaunchedEffect(isOpen) {
        while (true) {
            val chunk = withContext(Dispatchers.IO) { onDrainLogs() }
            if (chunk.isNotEmpty()) {
                onAppendLogs(chunk)
            }
            delay(LOG_POLL_INTERVAL_MS)
        }
    }

    var iramText by remember {
        mutableStateOf("0x${prefs.iramSpill.toUInt().toString(16)}")
    }
    LaunchedEffect(prefs.iramSpill) {
        if (parseFlexibleNonNegativeInt(iramText) != prefs.iramSpill) {
            iramText = "0x${prefs.iramSpill.toUInt().toString(16)}"
        }
    }
    val iramValid = remember(iramText) { parseFlexibleNonNegativeInt(iramText) != null }

    val descValid = remember(prefs.sm1SlotDescHex) { isValidHexUInt32(prefs.sm1SlotDescHex) }
    val arrayValid = remember(prefs.sm1SlotArrayHex) { isValidHexUInt32(prefs.sm1SlotArrayHex) }
    val pcmValid = remember(prefs.sm1SlotPcmHex) { isValidHexUInt32(prefs.sm1SlotPcmHex) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SheetBg,
        contentColor = TextLight,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.92f)
                .padding(horizontal = 16.dp),
        ) {
            // Header.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Setup & Diagnostics",
                        color = TextLight,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Classic 6G · Firmware-24.9.1.2 baseline",
                        color = TextMuted,
                        fontSize = 12.sp,
                    )
                }
                TextButton(onClick = onDismiss) {
                    Text("Close", color = AccentBlue, fontWeight = FontWeight.SemiBold)
                }
            }

            if (isBusy) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp),
                ) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = AccentBlue,
                        trackColor = CardBorder,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = busyLabel ?: "Working…",
                        color = AccentBlue,
                        fontSize = 12.sp,
                    )
                }
            }

            if (statusMessage != null) {
                val bg = when {
                    statusMessage.isError -> ErrBg
                    statusMessage.isWarning -> WarnBg
                    else -> OkBg
                }
                val fg = when {
                    statusMessage.isError -> ErrFg
                    statusMessage.isWarning -> WarnFg
                    else -> OkFg
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(bg)
                        .border(1.dp, fg.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = statusMessage.text,
                        color = fg,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 1. Firmware & Disk Artifacts
                SectionCard(title = "Firmware & Disk Artifacts") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { ososPicker.launch(arrayOf("*/*")) },
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Text("osos.bin", fontSize = 12.sp, color = TextLight)
                        }
                        OutlinedButton(
                            onClick = { diskPicker.launch(arrayOf("*/*")) },
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Text("E.img", fontSize = 12.sp, color = TextLight)
                        }
                        OutlinedButton(
                            onClick = { ipswPicker.launch(arrayOf("*/*")) },
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Text(".ipsw", fontSize = 12.sp, color = TextLight)
                        }
                    }

                    HorizontalDivider(color = CardBorder)

                    // osos status badges
                    ArtifactHeaderRow(
                        label = "osos_decrypted.bin",
                        badgeText = if (manifest.hasOsos) "READY" else "MISSING",
                        isOk = manifest.hasOsos,
                        isWarn = false,
                    )
                    if (manifest.hasOsos) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            StatusBadge(text = formatByteSize(manifest.ososSizeBytes), isOk = true)
                            manifest.ososEntropyBitsPerByte?.let { entropy ->
                                StatusBadge(
                                    text = String.format(Locale.US, "Entropy %.2f b/B · OK", entropy),
                                    isOk = true,
                                )
                            }
                            StatusBadge(
                                text = "ASCII hits: ${manifest.ososAsciiHits.size}",
                                isOk = manifest.ososAsciiHits.isNotEmpty(),
                                isWarn = manifest.ososAsciiHits.isEmpty(),
                            )
                        }
                        if (!manifest.ososSourceName.isNullOrBlank()) {
                            Text(
                                text = "Source: ${manifest.ososSourceName}",
                                color = TextMuted,
                                fontSize = 11.sp,
                            )
                        }
                    }

                    // Revision badge + 24.9.1.2 baseline warning
                    if (manifest.hasOsos || !manifest.revisionLabel.isNullOrBlank()) {
                        val revLabel = manifest.revisionLabel ?: "Unknown revision"
                        StatusBadge(
                            text = if (manifest.isVerifiedBaseline24_9_1_2) {
                                "Revision: $revLabel (verified baseline)"
                            } else {
                                "Revision: $revLabel"
                            },
                            isOk = manifest.isVerifiedBaseline24_9_1_2,
                            isWarn = !manifest.isVerifiedBaseline24_9_1_2,
                        )
                        if (!manifest.isVerifiedBaseline24_9_1_2) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(WarnBg)
                                    .padding(8.dp),
                            ) {
                                Text(
                                    text = manifest.revisionWarning
                                        ?: "Detected firmware differs from verified Firmware-24.9.1.2 baseline. SM1 slot addresses may need custom overrides in Advanced flags.",
                                    color = WarnFg,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = CardBorder)

                    // base_disk status badges
                    ArtifactHeaderRow(
                        label = "base_disk.img",
                        badgeText = if (manifest.hasBaseDisk) "READY" else "MISSING",
                        isOk = manifest.hasBaseDisk,
                        isWarn = false,
                    )
                    if (manifest.hasBaseDisk) {
                        val ipswEntry = manifest.ipswEntryName?.takeIf { it.isNotBlank() }
                        val bothFatMarkers = manifest.hasFatMarkerPrimary && manifest.hasFatMarkerBackup
                        val needsPatch = !bothFatMarkers || manifest.nonZeroHash58Count > 0
                        val originLabel = when {
                            ipswEntry != null -> "Built from IPSW ($ipswEntry)"
                            !needsPatch -> "Imported E.img (pre-patched)"
                            else -> "Imported E.img"
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            StatusBadge(text = formatByteSize(manifest.baseDiskSizeBytes), isOk = true)
                            StatusBadge(
                                text = originLabel,
                                isOk = true,
                                isWarn = false,
                            )
                            when {
                                needsPatch && prefs.sha1Off -> StatusBadge(
                                    text = "Auto-patched in overlay on boot",
                                    isOk = true,
                                    isWarn = false,
                                )
                                needsPatch && !prefs.sha1Off -> StatusBadge(
                                    text = "SHA1_OFF disabled — overlay patch skipped",
                                    isOk = false,
                                    isWarn = true,
                                )
                                else -> StatusBadge(
                                    text = "No overlay patch needed",
                                    isOk = true,
                                    isWarn = false,
                                )
                            }
                            StatusBadge(
                                text = "FAT p:${if (manifest.hasFatMarkerPrimary) "yes" else "no"} / b:${if (manifest.hasFatMarkerBackup) "yes" else "no"}",
                                isOk = bothFatMarkers,
                                isWarn = !bothFatMarkers,
                            )
                            StatusBadge(
                                text = "hash58 non-zero: ${manifest.nonZeroHash58Count}",
                                isOk = manifest.nonZeroHash58Count == 0,
                                isWarn = manifest.nonZeroHash58Count > 0,
                            )
                        }
                        manifest.diskMarkerLabel?.let { marker ->
                            Text(
                                text = "Disk check: $marker",
                                color = TextMuted,
                                fontSize = 11.sp,
                            )
                        }
                        manifest.ipswEntryName?.let { entry ->
                            Text(
                                text = "IPSW entry: $entry",
                                color = TextMuted,
                                fontSize = 11.sp,
                            )
                        }
                    }
                }

                // 2. Appearance & Controls
                SectionCard(title = "Appearance & Controls") {
                    Text("Faceplate", color = TextMuted, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FaceplateTheme.entries.forEach { theme ->
                            FilterChip(
                                selected = prefs.faceplate == theme,
                                onClick = { onUpdatePrefs { it.copy(faceplate = theme) } },
                                label = { Text(if (theme == FaceplateTheme.SILVER) "Silver" else "Black") },
                                colors = liePodChipColors(),
                            )
                        }
                    }

                    SwitchRow(
                        label = "Haptics (scroll & press ticks)",
                        checked = prefs.hapticsEnabled,
                        onCheckedChange = { enabled -> onUpdatePrefs { it.copy(hapticsEnabled = enabled) } },
                    )
                    SwitchRow(
                        label = "Clicker sound (synthesized 4 ms tick)",
                        checked = prefs.clickSoundEnabled,
                        onCheckedChange = { enabled -> onUpdatePrefs { it.copy(clickSoundEnabled = enabled) } },
                    )

                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Wheel sensitivity", color = TextLight, fontSize = 13.sp)
                            Text(
                                text = "${prefs.wheelDetentsPerRev} detents/rev",
                                color = AccentBlue,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        Slider(
                            value = prefs.wheelDetentsPerRev.coerceIn(12, 48).toFloat(),
                            onValueChange = { raw ->
                                onUpdatePrefs { it.copy(wheelDetentsPerRev = raw.roundToInt().coerceIn(12, 48)) }
                            },
                            valueRange = 12f..48f,
                            steps = 35,
                            colors = SliderDefaults.colors(
                                thumbColor = AccentBlue,
                                activeTrackColor = AccentBlue,
                                inactiveTrackColor = CardBorder,
                            ),
                        )
                    }
                }

                // 3. Expandable Advanced Classic 6G Flags
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(CardBg)
                        .border(1.dp, CardBorder, RoundedCornerShape(12.dp))
                        .padding(12.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { advancedExpanded = !advancedExpanded }
                            .padding(vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text(
                                text = "Advanced Classic 6G Flags",
                                color = TextLight,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "Apply changes via Restart iPod",
                                color = TextMuted,
                                fontSize = 11.sp,
                            )
                        }
                        Text(
                            text = if (advancedExpanded) "HIDE" else "SHOW",
                            color = AccentBlue,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }

                    AnimatedVisibility(visible = advancedExpanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = iramText,
                                onValueChange = { input ->
                                    iramText = input
                                    parseFlexibleNonNegativeInt(input)?.let { parsed ->
                                        onUpdatePrefs { it.copy(iramSpill = parsed) }
                                    }
                                },
                                label = { Text("iramSpill (hex or decimal)") },
                                isError = !iramValid,
                                supportingText = if (!iramValid) {
                                    { Text("Enter non-negative int (e.g. 0x10000)", color = ErrFg, fontSize = 11.sp) }
                                } else {
                                    null
                                },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                                colors = hexFieldColors(),
                            )

                            SwitchRow("sha1Off (auto-patch FAT & hash58)", prefs.sha1Off) { v ->
                                onUpdatePrefs { it.copy(sha1Off = v) }
                            }
                            SwitchRow("sm1Irq", prefs.sm1Irq) { v ->
                                onUpdatePrefs { it.copy(sm1Irq = v) }
                            }
                            SwitchRow("sm1Slots", prefs.sm1Slots) { v ->
                                onUpdatePrefs { it.copy(sm1Slots = v) }
                            }

                            Column {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text("sm1Nslots", color = TextLight, fontSize = 13.sp)
                                    Text(
                                        text = "${prefs.sm1Nslots}",
                                        color = AccentBlue,
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                                Slider(
                                    value = prefs.sm1Nslots.coerceIn(1, 16).toFloat(),
                                    onValueChange = { raw ->
                                        onUpdatePrefs { it.copy(sm1Nslots = raw.roundToInt().coerceIn(1, 16)) }
                                    },
                                    valueRange = 1f..16f,
                                    steps = 14,
                                    colors = SliderDefaults.colors(
                                        thumbColor = AccentBlue,
                                        activeTrackColor = AccentBlue,
                                        inactiveTrackColor = CardBorder,
                                    ),
                                )
                            }

                            SwitchRow("sm1Decode", prefs.sm1Decode) { v ->
                                onUpdatePrefs { it.copy(sm1Decode = v) }
                            }
                            SwitchRow("sm1FeedOff", prefs.sm1FeedOff) { v ->
                                onUpdatePrefs { it.copy(sm1FeedOff = v) }
                            }
                            SwitchRow("dispAlpha", prefs.dispAlpha) { v ->
                                onUpdatePrefs { it.copy(dispAlpha = v) }
                            }
                            SwitchRow("hleAudioDatapath", prefs.hleAudioDatapath) { v ->
                                onUpdatePrefs { it.copy(hleAudioDatapath = v) }
                            }
                            SwitchRow("hleAudioSustain", prefs.hleAudioSustain) { v ->
                                onUpdatePrefs { it.copy(hleAudioSustain = v) }
                            }

                            HorizontalDivider(color = CardBorder)

                            Text("PMU Charger", color = TextMuted, fontSize = 12.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PmuCharger.entries.forEach { charger ->
                                    FilterChip(
                                        selected = prefs.pmuCharger == charger,
                                        onClick = { onUpdatePrefs { it.copy(pmuCharger = charger) } },
                                        label = { Text(charger.name, fontSize = 11.sp) },
                                        colors = liePodChipColors(),
                                    )
                                }
                            }

                            HorizontalDivider(color = CardBorder)

                            Text("SM1 Profile", color = TextMuted, fontSize = 12.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(
                                    selected = prefs.sm1Profile == Sm1ProfileMode.BASE_24_9_1_2,
                                    onClick = { onUpdatePrefs { it.copy(sm1Profile = Sm1ProfileMode.BASE_24_9_1_2) } },
                                    label = { Text("Firmware-24.9.1.2", fontSize = 11.sp) },
                                    colors = liePodChipColors(),
                                )
                                FilterChip(
                                    selected = prefs.sm1Profile == Sm1ProfileMode.CUSTOM,
                                    onClick = { onUpdatePrefs { it.copy(sm1Profile = Sm1ProfileMode.CUSTOM) } },
                                    label = { Text("Custom", fontSize = 11.sp) },
                                    colors = liePodChipColors(),
                                )
                            }

                            if (prefs.sm1Profile == Sm1ProfileMode.CUSTOM) {
                                HexAddrField(
                                    label = "slot_desc (uint32 hex)",
                                    value = prefs.sm1SlotDescHex,
                                    isValid = descValid,
                                    defaultHint = EmulatorPreferences.DEFAULT_SM1_SLOT_DESC_HEX,
                                    onValueChange = { v -> onUpdatePrefs { it.copy(sm1SlotDescHex = v) } },
                                )
                                HexAddrField(
                                    label = "slot_array (uint32 hex)",
                                    value = prefs.sm1SlotArrayHex,
                                    isValid = arrayValid,
                                    defaultHint = EmulatorPreferences.DEFAULT_SM1_SLOT_ARRAY_HEX,
                                    onValueChange = { v -> onUpdatePrefs { it.copy(sm1SlotArrayHex = v) } },
                                )
                                HexAddrField(
                                    label = "slot_pcm (uint32 hex)",
                                    value = prefs.sm1SlotPcmHex,
                                    isValid = pcmValid,
                                    defaultHint = EmulatorPreferences.DEFAULT_SM1_SLOT_PCM_HEX,
                                    onValueChange = { v -> onUpdatePrefs { it.copy(sm1SlotPcmHex = v) } },
                                )
                            } else {
                                Text(
                                    text = "desc=${CoreConfig.DEFAULT_SM1_SLOT_DESC.toHex32()}  " +
                                        "array=${CoreConfig.DEFAULT_SM1_SLOT_ARRAY.toHex32()}  " +
                                        "pcm=${CoreConfig.DEFAULT_SM1_SLOT_PCM.toHex32()}",
                                    color = TextMuted,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }

                            HorizontalDivider(color = CardBorder)

                            Text("Trace Flags", color = TextMuted, fontSize = 12.sp)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                TRACE_OPTIONS.forEach { (label, bit) ->
                                    val enabled = (prefs.traceMask and bit) != 0
                                    FilterChip(
                                        selected = enabled,
                                        onClick = {
                                            onUpdatePrefs { current ->
                                                val nextMask = if (enabled) {
                                                    current.traceMask and bit.inv()
                                                } else {
                                                    current.traceMask or bit
                                                }
                                                current.copy(traceMask = nextMask)
                                            }
                                        },
                                        label = {
                                            Text(
                                                text = label,
                                                fontSize = 10.sp,
                                                fontFamily = FontFamily.Monospace,
                                            )
                                        },
                                        colors = liePodChipColors(),
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                TextButton(onClick = onResetFlagsToDefaults) {
                                    Text("Reset Flags to Defaults", color = WarnFg, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }

                // 4. Diagnostics Log Viewer
                SectionCard(title = "Diagnostics Console (live · 500 ms)") {
                    val vScroll = rememberScrollState()
                    val hScroll = rememberScrollState()
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(210.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF0C0F14))
                            .border(1.dp, CardBorder, RoundedCornerShape(8.dp))
                            .padding(8.dp),
                    ) {
                        SelectionContainer {
                            Text(
                                text = logBuffer.ifEmpty { "(no logs yet)" },
                                color = Color(0xFFC8EBD0),
                                fontSize = 10.5.sp,
                                lineHeight = 14.sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier
                                    .verticalScroll(vScroll)
                                    .horizontalScroll(hScroll),
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                val cm = context.getSystemService(ClipboardManager::class.java)
                                cm?.setPrimaryClip(ClipData.newPlainText("liePod Logs", logBuffer))
                                Toast.makeText(context, "Logs copied", Toast.LENGTH_SHORT).show()
                            },
                            enabled = logBuffer.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Text("Copy", fontSize = 12.sp, color = TextLight)
                        }
                        OutlinedButton(
                            onClick = {
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_SUBJECT, "liePod Classic 6G Logs")
                                    putExtra(Intent.EXTRA_TEXT, logBuffer)
                                }
                                try {
                                    context.startActivity(Intent.createChooser(sendIntent, "Export liePod logs"))
                                } catch (_: ActivityNotFoundException) {
                                    Toast.makeText(context, "No share target available", Toast.LENGTH_SHORT).show()
                                }
                            },
                            enabled = logBuffer.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Text("Share", fontSize = 12.sp, color = TextLight)
                        }
                        TextButton(onClick = onClearLogs) {
                            Text("Clear", fontSize = 12.sp, color = TextMuted)
                        }
                    }
                }

                // 5. Lifecycle Actions
                SectionCard(title = "Emulator Lifecycle") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = { showResetConfirm = true },
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Text("Reset State", fontSize = 12.sp, color = WarnFg, fontWeight = FontWeight.SemiBold)
                        }
                        Button(
                            onClick = onRestartEmulator,
                            enabled = !isBusy && manifest.hasOsos && manifest.hasBaseDisk,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AccentBlue,
                                contentColor = Color.White,
                            ),
                        ) {
                            Text("Restart iPod", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
            }
        }
    }

    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            containerColor = CardBg,
            titleContentColor = TextLight,
            textContentColor = TextMuted,
            title = { Text("Reset overlay state?") },
            text = {
                Text(
                    "Deletes and recreates overlay.qcow2 (preserving read-only base_disk.img and osos_decrypted.bin), re-applies FAT/hash58 patching when sha1Off is enabled, and restarts the emulator.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetConfirm = false
                        onResetState()
                    },
                ) {
                    Text("Reset State", color = WarnFg, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) {
                    Text("Cancel", color = TextLight)
                }
            },
        )
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CardBg)
            .border(1.dp, CardBorder, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            color = TextLight,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
        content()
    }
}

@Composable
private fun ArtifactHeaderRow(
    label: String,
    badgeText: String,
    isOk: Boolean,
    isWarn: Boolean,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            color = TextLight,
            fontSize = 12.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
        )
        StatusBadge(text = badgeText, isOk = isOk, isWarn = isWarn)
    }
}

@Composable
private fun StatusBadge(
    text: String,
    isOk: Boolean,
    isWarn: Boolean = false,
) {
    val bg = when {
        isWarn -> WarnBg
        isOk -> OkBg
        else -> ErrBg
    }
    val fg = when {
        isWarn -> WarnFg
        isOk -> OkFg
        else -> ErrFg
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(bg)
            .padding(horizontal = 7.dp, vertical = 3.dp),
    ) {
        Text(
            text = text,
            color = fg,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, color = TextLight, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun HexAddrField(
    label: String,
    value: String,
    isValid: Boolean,
    defaultHint: String,
    onValueChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        isError = !isValid,
        supportingText = if (!isValid) {
            { Text("Invalid uint32 hex — falls back to $defaultHint", color = ErrFg, fontSize = 11.sp) }
        } else {
            null
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
        textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.5.sp),
        colors = hexFieldColors(),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun liePodChipColors() = FilterChipDefaults.filterChipColors(
    containerColor = Color(0xFF252B36),
    labelColor = TextMuted,
    selectedContainerColor = AccentBlue.copy(alpha = 0.24f),
    selectedLabelColor = TextLight,
)

@Composable
private fun hexFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = TextLight,
    unfocusedTextColor = TextLight,
    focusedBorderColor = AccentBlue,
    unfocusedBorderColor = CardBorder,
    errorBorderColor = ErrFg,
    focusedLabelColor = AccentBlue,
    unfocusedLabelColor = TextMuted,
    errorLabelColor = ErrFg,
    cursorColor = AccentBlue,
)

private val TRACE_OPTIONS = listOf(
    "DISPTRACE" to TraceFlags.DISP,
    "WHEELTRACE" to TraceFlags.WHEEL,
    "SM1TRACE" to TraceFlags.SM1,
    "PMUTRACE" to TraceFlags.PMU,
    "ATATRACE" to TraceFlags.ATA,
    "LCDTRACE" to TraceFlags.LCD,
    "I2SCOUNT" to TraceFlags.I2SCOUNT,
    "DMATRACE" to TraceFlags.DMA,
)

internal fun appendCappedLog(existing: String, chunk: String, maxChars: Int = MAX_LOG_CHARS): String {
    if (chunk.isEmpty()) return existing
    val combined = existing + chunk
    if (combined.length <= maxChars) return combined
    val cut = combined.length - maxChars
    val newlineAfterCut = combined.indexOf('\n', startIndex = cut)
    return if (newlineAfterCut in cut until combined.length) {
        combined.substring(newlineAfterCut + 1)
    } else {
        combined.substring(cut)
    }
}

private fun isValidHexUInt32(raw: String): Boolean {
    val cleaned = raw.trim().removePrefix("0x").removePrefix("0X")
    if (cleaned.isEmpty()) return false
    val parsed = cleaned.toLongOrNull(16) ?: return false
    return parsed in 0L..0xFFFFFFFFL
}

private fun parseFlexibleNonNegativeInt(raw: String): Int? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val parsed = if (trimmed.startsWith("0x", ignoreCase = true)) {
        trimmed.substring(2).toLongOrNull(16)
    } else {
        trimmed.toLongOrNull(10)
    } ?: return null
    return if (parsed in 0L..Int.MAX_VALUE.toLong()) parsed.toInt() else null
}

private fun Long.toHex32(): String = "0x${(this and 0xFFFFFFFFL).toString(16)}"

private fun formatByteSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kib = bytes / 1024.0
    if (kib < 1024.0) return String.format(Locale.US, "%.1f KiB", kib)
    val mib = kib / 1024.0
    if (mib < 1024.0) return String.format(Locale.US, "%.2f MiB", mib)
    return String.format(Locale.US, "%.2f GiB", mib / 1024.0)
}
