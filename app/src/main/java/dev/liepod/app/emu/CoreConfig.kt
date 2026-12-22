package dev.liepod.app.emu

import org.json.JSONObject

enum class PmuCharger(val nativeValue: Int) {
    ADAPTER(0),
    USB(1),
    BATTERY(2);

    companion object {
        fun fromNativeValue(value: Int): PmuCharger =
            entries.firstOrNull { it.nativeValue == value } ?: USB

        fun fromName(name: String?): PmuCharger =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: USB
    }
}

object IpodButtons {
    const val MENU = 0
    const val PLAY_PAUSE = 1
    const val PREV = 2
    const val NEXT = 3
    const val SELECT = 4
}

object TraceFlags {
    const val DISP = 1 shl 0
    const val WHEEL = 1 shl 1
    const val SM1 = 1 shl 2
    const val PMU = 1 shl 3
    const val ATA = 1 shl 4
    const val LCD = 1 shl 5
    const val I2SCOUNT = 1 shl 6
    const val DMA = 1 shl 7
}

data class CoreConfig(
    val machineId: String = DEFAULT_MACHINE_ID,
    val kernelPath: String,
    val baseDiskPath: String,
    val diskOverlayPath: String,
    val cacheDir: String,
    val iramSpill: Int = DEFAULT_IRAM_SPILL,
    val sha1Off: Boolean = true,
    val sm1Irq: Boolean = true,
    val sm1Slots: Boolean = true,
    val sm1Nslots: Int = DEFAULT_SM1_NSLOTS,
    val sm1Decode: Boolean = true,
    val sm1FeedOff: Boolean = true,
    val sm1SlotDesc: Long = DEFAULT_SM1_SLOT_DESC,
    val sm1SlotArray: Long = DEFAULT_SM1_SLOT_ARRAY,
    val sm1SlotPcm: Long = DEFAULT_SM1_SLOT_PCM,
    val dispAlpha: Boolean = true,
    val pmuCharger: PmuCharger = PmuCharger.USB,
    val hleAudioDatapath: Boolean = true,
    val hleAudioSustain: Boolean = true,
    val traceMask: Int = 0,
) {
    fun toJson(): String = JSONObject().apply {
        put("machineId", machineId)
        put("kernelPath", kernelPath)
        put("baseDiskPath", baseDiskPath)
        put("diskOverlayPath", diskOverlayPath)
        put("cacheDir", cacheDir)
        put("iramSpill", iramSpill)
        put("sha1Off", sha1Off)
        put("sm1Irq", sm1Irq)
        put("sm1Slots", sm1Slots)
        put("sm1Nslots", sm1Nslots)
        put("sm1Decode", sm1Decode)
        put("sm1FeedOff", sm1FeedOff)
        put("sm1SlotDesc", sm1SlotDesc)
        put("sm1SlotArray", sm1SlotArray)
        put("sm1SlotPcm", sm1SlotPcm)
        put("dispAlpha", dispAlpha)
        put("pmuCharger", pmuCharger.nativeValue)
        put("hleAudioDatapath", hleAudioDatapath)
        put("hleAudioSustain", hleAudioSustain)
        put("traceMask", traceMask)
    }.toString()

    companion object {
        const val DEFAULT_MACHINE_ID = "iPod-Classic"
        const val DEFAULT_IRAM_SPILL = 0x10000
        const val DEFAULT_SM1_NSLOTS = 2
        const val DEFAULT_SM1_SLOT_DESC = 0x2203ff28L
        const val DEFAULT_SM1_SLOT_ARRAY = 0x22038000L
        const val DEFAULT_SM1_SLOT_PCM = 0x22038100L
        private const val MAX_UINT32 = 0xFFFFFFFFL

        fun fromJson(json: String): CoreConfig {
            val obj = JSONObject(json)
            val kernelPath = obj.getString("kernelPath")
            val baseDiskPath = obj.getString("baseDiskPath")
            val diskOverlayPath = obj.getString("diskOverlayPath")
            val cacheDir = obj.getString("cacheDir")
            require(kernelPath.isNotBlank()) { "kernelPath must not be blank" }
            require(baseDiskPath.isNotBlank()) { "baseDiskPath must not be blank" }
            require(diskOverlayPath.isNotBlank()) { "diskOverlayPath must not be blank" }
            require(cacheDir.isNotBlank()) { "cacheDir must not be blank" }

            val sm1Nslots = obj.optInt("sm1Nslots", DEFAULT_SM1_NSLOTS)
            require(sm1Nslots >= 0) { "sm1Nslots must be non-negative" }

            val slotDesc = obj.optLong("sm1SlotDesc", DEFAULT_SM1_SLOT_DESC)
            val slotArray = obj.optLong("sm1SlotArray", DEFAULT_SM1_SLOT_ARRAY)
            val slotPcm = obj.optLong("sm1SlotPcm", DEFAULT_SM1_SLOT_PCM)
            require(slotDesc in 0L..MAX_UINT32) { "sm1SlotDesc out of uint32 range" }
            require(slotArray in 0L..MAX_UINT32) { "sm1SlotArray out of uint32 range" }
            require(slotPcm in 0L..MAX_UINT32) { "sm1SlotPcm out of uint32 range" }

            val pmuRaw = obj.optInt("pmuCharger", PmuCharger.USB.nativeValue)
            require(pmuRaw in PmuCharger.ADAPTER.nativeValue..PmuCharger.BATTERY.nativeValue) {
                "pmuCharger out of range: $pmuRaw"
            }

            return CoreConfig(
                machineId = obj.optString("machineId", DEFAULT_MACHINE_ID).ifBlank { DEFAULT_MACHINE_ID },
                kernelPath = kernelPath,
                baseDiskPath = baseDiskPath,
                diskOverlayPath = diskOverlayPath,
                cacheDir = cacheDir,
                iramSpill = obj.optInt("iramSpill", DEFAULT_IRAM_SPILL),
                sha1Off = obj.optBoolean("sha1Off", true),
                sm1Irq = obj.optBoolean("sm1Irq", true),
                sm1Slots = obj.optBoolean("sm1Slots", true),
                sm1Nslots = sm1Nslots,
                sm1Decode = obj.optBoolean("sm1Decode", true),
                sm1FeedOff = obj.optBoolean("sm1FeedOff", true),
                sm1SlotDesc = slotDesc,
                sm1SlotArray = slotArray,
                sm1SlotPcm = slotPcm,
                dispAlpha = obj.optBoolean("dispAlpha", true),
                pmuCharger = PmuCharger.fromNativeValue(pmuRaw),
                hleAudioDatapath = obj.optBoolean("hleAudioDatapath", true),
                hleAudioSustain = obj.optBoolean("hleAudioSustain", true),
                traceMask = obj.optInt("traceMask", 0),
            )
        }
    }
}
