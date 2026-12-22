package dev.liepod.app.emu

import android.view.Surface
import dev.liepod.app.audio.MediaCodecAudioDecoder

/**
 * JNI binding to `libipod_jni.so`. Must only be referenced from the `:emu` process.
 *
 * Explicit load order ensures `libqemu-ipod.so` is resolved before `libipod_jni.so` on API 28.
 * Every `@JvmStatic external fun` signature matches `native/jni/ipod_jni.c` verbatim.
 */
object NativeCore {
    init {
        System.loadLibrary("qemu-ipod")
        System.loadLibrary("ipod_jni")
    }

    @JvmStatic
    external fun nativeSetDecoderBridge(decoder: MediaCodecAudioDecoder?)

    @JvmStatic
    external fun nativeCreate(
        machineId: String,
        kernelPath: String,
        baseDiskPath: String,
        diskOverlayPath: String,
        cacheDir: String,
        iramSpill: Int,
        sha1Off: Boolean,
        sm1Irq: Boolean,
        sm1Slots: Boolean,
        sm1Decode: Boolean,
        sm1FeedOff: Boolean,
        dispAlpha: Boolean,
        hleAudioDatapath: Boolean,
        hleAudioSustain: Boolean,
        sm1Nslots: Int,
        pmuCharger: Int,
        sm1SlotDesc: Int,
        sm1SlotArray: Int,
        sm1SlotPcm: Int,
        traceMask: Int,
    ): Int

    @JvmStatic
    external fun nativeStart(): Int

    @JvmStatic
    external fun nativePause(): Int

    @JvmStatic
    external fun nativeResume(): Int

    @JvmStatic
    external fun nativeStop(): Int

    @JvmStatic
    external fun nativeDestroy()

    @JvmStatic
    external fun nativeSetSurface(surface: Surface?)

    @JvmStatic
    external fun nativeWheelScroll(deltaTicks: Int)

    @JvmStatic
    external fun nativeButtonEvent(buttonId: Int, pressed: Boolean)

    @JvmStatic
    external fun nativeSetHold(locked: Boolean)

    @JvmStatic
    external fun nativeResetOverlay(
        basePath: String,
        overlayPath: String,
        sha1Off: Boolean,
    ): String

    @JvmStatic
    external fun nativeDrainLogs(): String
}
