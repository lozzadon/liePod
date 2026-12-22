package dev.liepod.app.emu

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.view.Surface
import dev.liepod.app.audio.MediaCodecAudioDecoder
import java.io.File

/**
 * Isolated `:emu` process service hosting QEMU and `libipod_jni.so`.
 *
 * Upstream QEMU 8.2.0 holds irreversible global state, so restarts must invoke
 * [IEmuService.shutdownAndKill] and rebind to a fresh `:emu` process.
 */
class EmuService : Service() {

    private val stateLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var nativeLoaded = false
    private var coreCreated = false
    private var coreStarted = false
    private var isStarting = false
    private var isResettingOverlay = false
    private var everStarted = false
    private var shutdownRequested = false
    private var killScheduled = false

    private val killProcessRunnable = Runnable {
        Process.killProcess(Process.myPid())
    }

    private val binder = object : IEmuService.Stub() {
        override fun configureAndStart(configJson: String): Int {
            val config = try {
                CoreConfig.fromJson(configJson)
            } catch (_: Exception) {
                return ERR_EINVAL
            }

            if (!File(config.kernelPath).isFile || !File(config.baseDiskPath).isFile) {
                return ERR_ENOENT
            }
            File(config.diskOverlayPath).parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs()) {
                    return ERR_EIO
                }
            }
            val cache = File(config.cacheDir)
            if (!cache.exists() && !cache.mkdirs()) {
                return ERR_EIO
            }

            synchronized(stateLock) {
                if (shutdownRequested || everStarted) {
                    return ERR_EALREADY
                }
                if (isStarting || coreStarted || isResettingOverlay) {
                    return ERR_EBUSY
                }
                isStarting = true
                nativeLoaded = true
            }

            NativeCore.nativeSetDecoderBridge(MediaCodecAudioDecoder)

            val createRc = NativeCore.nativeCreate(
                machineId = config.machineId,
                kernelPath = config.kernelPath,
                baseDiskPath = config.baseDiskPath,
                diskOverlayPath = config.diskOverlayPath,
                cacheDir = config.cacheDir,
                iramSpill = config.iramSpill,
                sha1Off = config.sha1Off,
                sm1Irq = config.sm1Irq,
                sm1Slots = config.sm1Slots,
                sm1Decode = config.sm1Decode,
                sm1FeedOff = config.sm1FeedOff,
                dispAlpha = config.dispAlpha,
                hleAudioDatapath = config.hleAudioDatapath,
                hleAudioSustain = config.hleAudioSustain,
                sm1Nslots = config.sm1Nslots,
                pmuCharger = config.pmuCharger.nativeValue,
                sm1SlotDesc = config.sm1SlotDesc.toInt(),
                sm1SlotArray = config.sm1SlotArray.toInt(),
                sm1SlotPcm = config.sm1SlotPcm.toInt(),
                traceMask = config.traceMask,
            )

            if (createRc != 0) {
                NativeCore.nativeSetDecoderBridge(null)
                synchronized(stateLock) {
                    isStarting = false
                }
                return createRc
            }

            val abortedBeforeStart = synchronized(stateLock) {
                coreCreated = true
                shutdownRequested
            }
            if (abortedBeforeStart) {
                teardownNative()
                return ERR_EALREADY
            }

            val startRc = NativeCore.nativeStart()
            if (startRc != 0) {
                teardownNative()
                synchronized(stateLock) {
                    isStarting = false
                    coreStarted = false
                    if (startRc == ERR_EALREADY || startRc == ERR_EIO || startRc == ERR_ECANCELED) {
                        everStarted = true
                    }
                }
                return startRc
            }

            val abortedAfterStart = synchronized(stateLock) {
                isStarting = false
                everStarted = true
                if (shutdownRequested) {
                    coreStarted = false
                    true
                } else {
                    coreStarted = true
                    false
                }
            }
            if (abortedAfterStart) {
                teardownNative()
                return ERR_EALREADY
            }
            return 0
        }

        override fun attachSurface(surface: Surface?) {
            val canAttach = synchronized(stateLock) { nativeLoaded && !shutdownRequested }
            if (!canAttach) {
                surface?.release()
                return
            }
            try {
                NativeCore.nativeSetSurface(surface)
            } finally {
                // nativeSetSurface acquires its own ANativeWindow reference; release the Binder copy.
                surface?.release()
            }
        }

        override fun detachSurface() {
            val loaded = synchronized(stateLock) { nativeLoaded }
            if (loaded) {
                NativeCore.nativeSetSurface(null)
            }
        }

        override fun pause(): Int {
            val active = synchronized(stateLock) { coreStarted && !shutdownRequested }
            if (!active) return ERR_EINVAL
            return NativeCore.nativePause()
        }

        override fun resume(): Int {
            val active = synchronized(stateLock) { coreStarted && !shutdownRequested }
            if (!active) return ERR_EINVAL
            return NativeCore.nativeResume()
        }

        override fun wheelScroll(deltaTicks: Int) {
            val active = synchronized(stateLock) { coreStarted && !shutdownRequested }
            if (active) {
                NativeCore.nativeWheelScroll(deltaTicks)
            }
        }

        override fun buttonEvent(buttonId: Int, pressed: Boolean) {
            val active = synchronized(stateLock) { coreStarted && !shutdownRequested }
            if (active) {
                NativeCore.nativeButtonEvent(buttonId, pressed)
            }
        }

        override fun setHold(locked: Boolean) {
            val active = synchronized(stateLock) { coreStarted && !shutdownRequested }
            if (active) {
                NativeCore.nativeSetHold(locked)
            }
        }

        override fun resetOverlay(basePath: String, overlayPath: String, sha1Off: Boolean): String {
            if (basePath.isBlank() || overlayPath.isBlank()) {
                return """{"ok":false,"error":$ERR_EINVAL}"""
            }
            synchronized(stateLock) {
                if (shutdownRequested) {
                    return """{"ok":false,"error":$ERR_EALREADY}"""
                }
                if (isStarting || coreStarted || isResettingOverlay) {
                    return """{"ok":false,"error":$ERR_EBUSY}"""
                }
                isResettingOverlay = true
                nativeLoaded = true
            }
            return try {
                NativeCore.nativeResetOverlay(basePath, overlayPath, sha1Off)
            } finally {
                synchronized(stateLock) {
                    isResettingOverlay = false
                }
            }
        }

        override fun drainLogs(): String {
            val loaded = synchronized(stateLock) { nativeLoaded }
            if (!loaded) return ""
            return NativeCore.nativeDrainLogs()
        }

        override fun shutdownAndKill() {
            synchronized(stateLock) {
                shutdownRequested = true
            }
            teardownNative()
            stopSelf()
            scheduleKillProcess()
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        val shouldKill = synchronized(stateLock) {
            val hadShutdown = shutdownRequested
            shutdownRequested = true
            everStarted || coreStarted || isStarting || hadShutdown
        }
        teardownNative()
        // Do NOT cancel killProcessRunnable here; an immediate unbindService() after
        // shutdownAndKill() must still let :emu exit so QEMU globals start clean next bind.
        if (shouldKill) {
            scheduleKillProcess()
        }
        super.onDestroy()
    }

    private fun scheduleKillProcess() {
        val shouldPost = synchronized(stateLock) {
            if (killScheduled) {
                false
            } else {
                killScheduled = true
                true
            }
        }
        if (shouldPost) {
            // Allow the synchronous AIDL reply to flush before terminating the :emu process.
            mainHandler.postDelayed(killProcessRunnable, KILL_DELAY_MS)
        }
    }

    private fun teardownNative() {
        val shouldTearDown = synchronized(stateLock) {
            val loaded = nativeLoaded
            val active = loaded || coreCreated || coreStarted || isStarting
            coreCreated = false
            coreStarted = false
            isStarting = false
            active
        }
        if (!shouldTearDown) return

        NativeCore.nativeSetSurface(null)
        NativeCore.nativeStop()
        NativeCore.nativeDestroy()
        NativeCore.nativeSetDecoderBridge(null)
    }

    companion object {
        const val ERR_ENOENT = -2
        const val ERR_EIO = -5
        const val ERR_EBUSY = -16
        const val ERR_EINVAL = -22
        const val ERR_EALREADY = -114
        const val ERR_ECANCELED = -125

        private const val KILL_DELAY_MS = 50L
    }
}
