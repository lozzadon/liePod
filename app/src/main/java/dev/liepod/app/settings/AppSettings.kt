package dev.liepod.app.settings

import android.content.Context
import android.content.SharedPreferences
import dev.liepod.app.emu.CoreConfig
import dev.liepod.app.emu.PmuCharger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class FaceplateTheme {
    SILVER,
    BLACK;

    companion object {
        fun fromName(name: String?): FaceplateTheme =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: SILVER
    }
}

enum class Sm1ProfileMode {
    BASE_24_9_1_2,
    CUSTOM;

    companion object {
        fun fromName(name: String?): Sm1ProfileMode =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: BASE_24_9_1_2
    }
}

data class EmulatorPreferences(
    val faceplate: FaceplateTheme = FaceplateTheme.SILVER,
    val hapticsEnabled: Boolean = true,
    val clickSoundEnabled: Boolean = true,
    val wheelDetentsPerRev: Int = DEFAULT_WHEEL_DETENTS_PER_REV,
    val sm1Profile: Sm1ProfileMode = Sm1ProfileMode.BASE_24_9_1_2,
    val sm1SlotDescHex: String = DEFAULT_SM1_SLOT_DESC_HEX,
    val sm1SlotArrayHex: String = DEFAULT_SM1_SLOT_ARRAY_HEX,
    val sm1SlotPcmHex: String = DEFAULT_SM1_SLOT_PCM_HEX,
    val iramSpill: Int = CoreConfig.DEFAULT_IRAM_SPILL,
    val sha1Off: Boolean = true,
    val sm1Irq: Boolean = true,
    val sm1Slots: Boolean = true,
    val sm1Nslots: Int = CoreConfig.DEFAULT_SM1_NSLOTS,
    val sm1Decode: Boolean = true,
    val sm1FeedOff: Boolean = true,
    val dispAlpha: Boolean = true,
    val pmuCharger: PmuCharger = PmuCharger.USB,
    val hleAudioDatapath: Boolean = true,
    val hleAudioSustain: Boolean = true,
    val traceMask: Int = 0,
) {
    fun toCoreConfig(
        kernelPath: String,
        baseDiskPath: String,
        diskOverlayPath: String,
        cacheDir: String,
        machineId: String = CoreConfig.DEFAULT_MACHINE_ID,
    ): CoreConfig {
        val (slotDesc, slotArray, slotPcm) = if (sm1Profile == Sm1ProfileMode.CUSTOM) {
            Triple(
                parseHexUInt32OrDefault(sm1SlotDescHex, CoreConfig.DEFAULT_SM1_SLOT_DESC),
                parseHexUInt32OrDefault(sm1SlotArrayHex, CoreConfig.DEFAULT_SM1_SLOT_ARRAY),
                parseHexUInt32OrDefault(sm1SlotPcmHex, CoreConfig.DEFAULT_SM1_SLOT_PCM),
            )
        } else {
            Triple(
                CoreConfig.DEFAULT_SM1_SLOT_DESC,
                CoreConfig.DEFAULT_SM1_SLOT_ARRAY,
                CoreConfig.DEFAULT_SM1_SLOT_PCM,
            )
        }

        return CoreConfig(
            machineId = machineId,
            kernelPath = kernelPath,
            baseDiskPath = baseDiskPath,
            diskOverlayPath = diskOverlayPath,
            cacheDir = cacheDir,
            iramSpill = iramSpill.coerceAtLeast(0),
            sha1Off = sha1Off,
            sm1Irq = sm1Irq,
            sm1Slots = sm1Slots,
            sm1Nslots = sm1Nslots.coerceIn(1, 16),
            sm1Decode = sm1Decode,
            sm1FeedOff = sm1FeedOff,
            sm1SlotDesc = slotDesc,
            sm1SlotArray = slotArray,
            sm1SlotPcm = slotPcm,
            dispAlpha = dispAlpha,
            pmuCharger = pmuCharger,
            hleAudioDatapath = hleAudioDatapath,
            hleAudioSustain = hleAudioSustain,
            traceMask = traceMask,
        )
    }

    companion object {
        const val DEFAULT_WHEEL_DETENTS_PER_REV = 24
        const val DEFAULT_SM1_SLOT_DESC_HEX = "0x2203ff28"
        const val DEFAULT_SM1_SLOT_ARRAY_HEX = "0x22038000"
        const val DEFAULT_SM1_SLOT_PCM_HEX = "0x22038100"
        private const val MAX_UINT32 = 0xFFFFFFFFL

        fun parseHexUInt32OrDefault(raw: String, default: Long): Long {
            val cleaned = raw.trim().removePrefix("0x").removePrefix("0X")
            if (cleaned.isEmpty()) return default
            val parsed = cleaned.toLongOrNull(16) ?: return default
            return if (parsed in 0L..MAX_UINT32) parsed else default
        }
    }
}

/**
 * SharedPreferences-backed settings repository exposing a [StateFlow] of [EmulatorPreferences].
 */
class AppSettings(private val prefs: SharedPreferences) {

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    private val _preferences = MutableStateFlow(readFromPrefs())
    val preferences: StateFlow<EmulatorPreferences> = _preferences.asStateFlow()

    fun update(transform: (EmulatorPreferences) -> EmulatorPreferences) {
        val next = sanitize(transform(_preferences.value))
        writeToPrefs(next)
        _preferences.value = next
    }

    fun setFaceplate(faceplate: FaceplateTheme) = update { it.copy(faceplate = faceplate) }
    fun setHapticsEnabled(enabled: Boolean) = update { it.copy(hapticsEnabled = enabled) }
    fun setClickSoundEnabled(enabled: Boolean) = update { it.copy(clickSoundEnabled = enabled) }
    fun setWheelDetentsPerRev(detents: Int) = update { it.copy(wheelDetentsPerRev = detents) }
    fun setPmuCharger(charger: PmuCharger) = update { it.copy(pmuCharger = charger) }
    fun setTraceFlag(flag: Int, enabled: Boolean) = update { prefs ->
        val mask = if (enabled) prefs.traceMask or flag else prefs.traceMask and flag.inv()
        prefs.copy(traceMask = mask)
    }

    fun resetToDefaults() {
        val defaults = EmulatorPreferences()
        writeToPrefs(defaults)
        _preferences.value = defaults
    }

    private fun sanitize(value: EmulatorPreferences): EmulatorPreferences = value.copy(
        wheelDetentsPerRev = value.wheelDetentsPerRev.coerceIn(8, 72),
        sm1Nslots = value.sm1Nslots.coerceIn(1, 16),
        iramSpill = value.iramSpill.coerceAtLeast(0),
        sm1SlotDescHex = value.sm1SlotDescHex.trim(),
        sm1SlotArrayHex = value.sm1SlotArrayHex.trim(),
        sm1SlotPcmHex = value.sm1SlotPcmHex.trim(),
    )

    private fun readFromPrefs(): EmulatorPreferences {
        val defaults = EmulatorPreferences()
        return sanitize(
            EmulatorPreferences(
                faceplate = FaceplateTheme.fromName(prefs.getString(KEY_FACEPLATE, defaults.faceplate.name)),
                hapticsEnabled = prefs.getBoolean(KEY_HAPTICS, defaults.hapticsEnabled),
                clickSoundEnabled = prefs.getBoolean(KEY_CLICK_SOUND, defaults.clickSoundEnabled),
                wheelDetentsPerRev = prefs.getInt(KEY_WHEEL_DETENTS, defaults.wheelDetentsPerRev),
                sm1Profile = Sm1ProfileMode.fromName(prefs.getString(KEY_SM1_PROFILE, defaults.sm1Profile.name)),
                sm1SlotDescHex = prefs.getString(KEY_SM1_SLOT_DESC_HEX, defaults.sm1SlotDescHex)
                    ?: defaults.sm1SlotDescHex,
                sm1SlotArrayHex = prefs.getString(KEY_SM1_SLOT_ARRAY_HEX, defaults.sm1SlotArrayHex)
                    ?: defaults.sm1SlotArrayHex,
                sm1SlotPcmHex = prefs.getString(KEY_SM1_SLOT_PCM_HEX, defaults.sm1SlotPcmHex)
                    ?: defaults.sm1SlotPcmHex,
                iramSpill = prefs.getInt(KEY_IRAM_SPILL, defaults.iramSpill),
                sha1Off = prefs.getBoolean(KEY_SHA1_OFF, defaults.sha1Off),
                sm1Irq = prefs.getBoolean(KEY_SM1_IRQ, defaults.sm1Irq),
                sm1Slots = prefs.getBoolean(KEY_SM1_SLOTS, defaults.sm1Slots),
                sm1Nslots = prefs.getInt(KEY_SM1_NSLOTS, defaults.sm1Nslots),
                sm1Decode = prefs.getBoolean(KEY_SM1_DECODE, defaults.sm1Decode),
                sm1FeedOff = prefs.getBoolean(KEY_SM1_FEED_OFF, defaults.sm1FeedOff),
                dispAlpha = prefs.getBoolean(KEY_DISP_ALPHA, defaults.dispAlpha),
                pmuCharger = PmuCharger.fromName(prefs.getString(KEY_PMU_CHARGER, defaults.pmuCharger.name)),
                hleAudioDatapath = prefs.getBoolean(KEY_HLE_AUDIO_DATAPATH, defaults.hleAudioDatapath),
                hleAudioSustain = prefs.getBoolean(KEY_HLE_AUDIO_SUSTAIN, defaults.hleAudioSustain),
                traceMask = prefs.getInt(KEY_TRACE_MASK, defaults.traceMask),
            ),
        )
    }

    private fun writeToPrefs(value: EmulatorPreferences) {
        prefs.edit()
            .putString(KEY_FACEPLATE, value.faceplate.name)
            .putBoolean(KEY_HAPTICS, value.hapticsEnabled)
            .putBoolean(KEY_CLICK_SOUND, value.clickSoundEnabled)
            .putInt(KEY_WHEEL_DETENTS, value.wheelDetentsPerRev)
            .putString(KEY_SM1_PROFILE, value.sm1Profile.name)
            .putString(KEY_SM1_SLOT_DESC_HEX, value.sm1SlotDescHex)
            .putString(KEY_SM1_SLOT_ARRAY_HEX, value.sm1SlotArrayHex)
            .putString(KEY_SM1_SLOT_PCM_HEX, value.sm1SlotPcmHex)
            .putInt(KEY_IRAM_SPILL, value.iramSpill)
            .putBoolean(KEY_SHA1_OFF, value.sha1Off)
            .putBoolean(KEY_SM1_IRQ, value.sm1Irq)
            .putBoolean(KEY_SM1_SLOTS, value.sm1Slots)
            .putInt(KEY_SM1_NSLOTS, value.sm1Nslots)
            .putBoolean(KEY_SM1_DECODE, value.sm1Decode)
            .putBoolean(KEY_SM1_FEED_OFF, value.sm1FeedOff)
            .putBoolean(KEY_DISP_ALPHA, value.dispAlpha)
            .putString(KEY_PMU_CHARGER, value.pmuCharger.name)
            .putBoolean(KEY_HLE_AUDIO_DATAPATH, value.hleAudioDatapath)
            .putBoolean(KEY_HLE_AUDIO_SUSTAIN, value.hleAudioSustain)
            .putInt(KEY_TRACE_MASK, value.traceMask)
            .apply()
    }

    companion object {
        const val PREFS_NAME = "liepod_settings"

        private const val KEY_FACEPLATE = "faceplate"
        private const val KEY_HAPTICS = "haptics_enabled"
        private const val KEY_CLICK_SOUND = "click_sound_enabled"
        private const val KEY_WHEEL_DETENTS = "wheel_detents_per_rev"
        private const val KEY_SM1_PROFILE = "sm1_profile"
        private const val KEY_SM1_SLOT_DESC_HEX = "sm1_slot_desc_hex"
        private const val KEY_SM1_SLOT_ARRAY_HEX = "sm1_slot_array_hex"
        private const val KEY_SM1_SLOT_PCM_HEX = "sm1_slot_pcm_hex"
        private const val KEY_IRAM_SPILL = "iram_spill"
        private const val KEY_SHA1_OFF = "sha1_off"
        private const val KEY_SM1_IRQ = "sm1_irq"
        private const val KEY_SM1_SLOTS = "sm1_slots"
        private const val KEY_SM1_NSLOTS = "sm1_nslots"
        private const val KEY_SM1_DECODE = "sm1_decode"
        private const val KEY_SM1_FEED_OFF = "sm1_feed_off"
        private const val KEY_DISP_ALPHA = "disp_alpha"
        private const val KEY_PMU_CHARGER = "pmu_charger"
        private const val KEY_HLE_AUDIO_DATAPATH = "hle_audio_datapath"
        private const val KEY_HLE_AUDIO_SUSTAIN = "hle_audio_sustain"
        private const val KEY_TRACE_MASK = "trace_mask"
    }
}
