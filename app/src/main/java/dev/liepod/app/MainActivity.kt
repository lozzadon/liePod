package dev.liepod.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.RemoteException
import android.provider.OpenableColumns
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.liepod.app.audio.ClickSoundPlayer
import dev.liepod.app.emu.EmuService
import dev.liepod.app.emu.IEmuService
import dev.liepod.app.importer.ArtifactStore
import dev.liepod.app.importer.ImportOutcome
import dev.liepod.app.ui.ClassicFaceplate
import dev.liepod.app.ui.DrawerStatusMessage
import dev.liepod.app.ui.SetupDiagnosticsDrawer
import dev.liepod.app.ui.appendCappedLog
import dev.liepod.app.settings.AppSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

private enum class CoreState {
    MISSING_ARTIFACTS,
    BINDING,
    STARTING,
    RUNNING,
    PAUSED,
    ERROR,
}

class MainActivity : ComponentActivity() {

    private lateinit var settings: AppSettings
    private lateinit var artifactStore: ArtifactStore
    private lateinit var clickSoundPlayer: ClickSoundPlayer

    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lifecycleMutex = Mutex()
    private val surfaceLock = Any()
    private val surfaceGeneration = AtomicLong(0L)

    @Volatile
    private var emuService: IEmuService? = null
    private var isBound = false
    private var pendingBindDeferred: CompletableDeferred<IEmuService?>? = null
    private var suppressAutoStartOnConnect = false

    @Volatile
    private var currentSurface: Surface? = null
    private var isActivityStarted = false
    @Volatile
    private var isActivityResumed = false

    private var manifestState by mutableStateOf(dev.liepod.app.importer.ArtifactManifest())
    private var isReadyToBootState by mutableStateOf(false)
    private var coreState by mutableStateOf(CoreState.MISSING_ARTIFACTS)
    private var bootError by mutableStateOf<String?>(null)
    private var holdLocked by mutableStateOf(false)
    private var drawerOpen by mutableStateOf(false)
    private var isBusy by mutableStateOf(false)
    private var busyLabel by mutableStateOf<String?>(null)
    private var statusMessage by mutableStateOf<DrawerStatusMessage?>(null)
    private var logBuffer by mutableStateOf("")

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val stub = IEmuService.Stub.asInterface(service)
            emuService = stub
            pendingBindDeferred?.complete(stub)
            if (!suppressAutoStartOnConnect) {
                activityScope.launch {
                    lifecycleMutex.withLock {
                        bootIfReadyLocked(stub)
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            emuService = null
            pendingBindDeferred?.complete(null)
            if (coreState == CoreState.RUNNING || coreState == CoreState.STARTING || coreState == CoreState.PAUSED) {
                appendHostLog("[host] :emu service disconnected unexpectedly")
                coreState = CoreState.ERROR
                bootError = "Emulator process stopped. Open Setup & Logs or tap Restart iPod."
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        settings = AppSettings(this)
        artifactStore = ArtifactStore.fromContext(this)
        clickSoundPlayer = ClickSoundPlayer(this)

        manifestState = artifactStore.loadManifest()
        val ready = artifactStore.isReadyToBoot()
        isReadyToBootState = ready
        coreState = if (ready) CoreState.BINDING else CoreState.MISSING_ARTIFACTS

        setContent {
            val prefs by settings.preferences.collectAsState()
            val isReadyToBoot = isReadyToBootState
            val (statusLabel, isErr, isRunning) = when (coreState) {
                CoreState.MISSING_ARTIFACTS -> Triple("Setup", false, false)
                CoreState.BINDING -> Triple("Binding", false, false)
                CoreState.STARTING -> Triple("Booting", false, false)
                CoreState.RUNNING -> Triple("Running", false, true)
                CoreState.PAUSED -> Triple("Paused", false, false)
                CoreState.ERROR -> Triple("Error", true, false)
            }

            MaterialTheme(colorScheme = darkColorScheme()) {
                ClassicFaceplate(
                    faceplate = prefs.faceplate,
                    holdLocked = holdLocked,
                    isReadyToBoot = isReadyToBoot,
                    hasOsos = manifestState.hasOsos,
                    hasBaseDisk = manifestState.hasBaseDisk,
                    statusLabel = statusLabel,
                    statusIsError = isErr,
                    statusIsRunning = isRunning,
                    bootError = bootError,
                    detentsPerRev = prefs.wheelDetentsPerRev,
                    hapticsEnabled = prefs.hapticsEnabled,
                    clickSoundEnabled = prefs.clickSoundEnabled,
                    onToggleHold = {
                        val next = !holdLocked
                        holdLocked = next
                        sendHold(next)
                    },
                    onOpenDrawer = { drawerOpen = true },
                    onSurfaceAvailable = { surface ->
                        currentSurface = surface
                        sendAttachSurface(surface)
                    },
                    onSurfaceDestroyed = {
                        currentSurface = null
                        sendDetachSurface()
                    },
                    onWheelScroll = ::sendWheelScroll,
                    onButtonEvent = ::sendButtonEvent,
                    onPlayClickSound = { clickSoundPlayer.playClick() },
                )

                SetupDiagnosticsDrawer(
                    isOpen = drawerOpen,
                    manifest = manifestState,
                    prefs = prefs,
                    isBusy = isBusy,
                    busyLabel = busyLabel,
                    statusMessage = statusMessage,
                    logBuffer = logBuffer,
                    onAppendLogs = { chunk ->
                        logBuffer = appendCappedLog(logBuffer, chunk)
                    },
                    onClearLogs = { logBuffer = "" },
                    onDrainLogs = ::drainEmuLogsBlocking,
                    onDismiss = { drawerOpen = false },
                    onImportOsos = { uri -> handleImport(uri, ImportKind.OSOS) },
                    onImportDiskImage = { uri -> handleImport(uri, ImportKind.DISK_IMAGE) },
                    onImportIpsw = { uri -> handleImport(uri, ImportKind.IPSW) },
                    onUpdatePrefs = { transform -> settings.update(transform) },
                    onResetFlagsToDefaults = {
                        settings.resetToDefaults()
                        statusMessage = DrawerStatusMessage("Flags reset to Firmware-24.9.1.2 defaults.")
                        appendHostLog("[host] flags reset to defaults")
                    },
                    onResetState = {
                        activityScope.launch { resetOverlayAndRestart() }
                    },
                    onRestartEmulator = {
                        activityScope.launch { restartEmulator() }
                    },
                )
            }
        }

        if (ready) {
            bindEmuService(autoStart = true)
        }
    }

    override fun onStart() {
        super.onStart()
        isActivityStarted = true
        val ready = artifactStore.isReadyToBoot()
        isReadyToBootState = ready
        if (!isBound && ready && coreState != CoreState.ERROR) {
            bindEmuService(autoStart = true)
        }
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        isReadyToBootState = artifactStore.isReadyToBoot()
        currentSurface?.let { surface ->
            if (surface.isValid) {
                sendAttachSurface(surface)
            }
        }
        schedulePauseResumeSync()
    }

    override fun onPause() {
        isActivityResumed = false
        schedulePauseResumeSync()
        super.onPause()
    }

    override fun onStop() {
        isActivityStarted = false
        isActivityResumed = false
        schedulePauseResumeSync()
        super.onStop()
    }

    override fun onDestroy() {
        currentSurface = null
        sendDetachSurface()
        unbindEmuServiceSafely()
        activityScope.cancel()
        clickSoundPlayer.release()
        super.onDestroy()
    }

    private fun schedulePauseResumeSync() {
        activityScope.launch {
            lifecycleMutex.withLock {
                syncPauseResumeLocked()
            }
        }
    }

    private suspend fun syncPauseResumeLocked() {
        repeat(2) {
            val service = emuService ?: return
            if (isActivityResumed) {
                if (coreState != CoreState.PAUSED) return
                val rc = withContext(Dispatchers.IO) {
                    safeEmuCall(EmuService.ERR_EIO) { service.resume() }
                }
                if (emuService !== service) return
                if (rc == 0) {
                    coreState = CoreState.RUNNING
                } else {
                    appendHostLog("[host] resume() returned $rc")
                    return
                }
                // Re-check in case onPause() arrived while resume() was in flight.
                if (isActivityResumed) return
            } else {
                if (coreState != CoreState.RUNNING) return
                val rc = withContext(Dispatchers.IO) {
                    safeEmuCall(EmuService.ERR_EIO) { service.pause() }
                }
                if (emuService !== service) return
                if (rc == 0) {
                    coreState = CoreState.PAUSED
                } else if (rc != EmuService.ERR_EINVAL) {
                    appendHostLog("[host] pause() returned $rc")
                    return
                } else {
                    return
                }
                // If onResume() arrived while pause() was in flight, loop immediately to resume().
                if (!isActivityResumed) return
            }
        }
    }

    private suspend fun bootIfReadyLocked(service: IEmuService) {
        val ready = artifactStore.isReadyToBoot()
        isReadyToBootState = ready
        if (!ready) {
            coreState = CoreState.MISSING_ARTIFACTS
            bootError = null
            return
        }
        if (emuService !== service) return
        if (coreState == CoreState.RUNNING || coreState == CoreState.PAUSED || coreState == CoreState.STARTING) {
            return
        }

        coreState = CoreState.STARTING
        bootError = null

        val prefs = settings.preferences.value
        val configJson = prefs.toCoreConfig(
            kernelPath = artifactStore.ososFile.absolutePath,
            baseDiskPath = artifactStore.baseDiskFile.absolutePath,
            diskOverlayPath = artifactStore.overlayFile.absolutePath,
            cacheDir = artifactStore.cacheDir.absolutePath,
        ).toJson()

        appendHostLog("[host] configureAndStart(sha1Off=${prefs.sha1Off}, iramSpill=0x${prefs.iramSpill.toUInt().toString(16)})")
        val rc = withContext(Dispatchers.IO) {
            safeEmuCall(EmuService.ERR_EIO) { service.configureAndStart(configJson) }
        }
        if (emuService !== service) return

        if (rc != 0) {
            val tail = withContext(Dispatchers.IO) { drainEmuLogsBlocking() }
            if (tail.isNotEmpty()) {
                logBuffer = appendCappedLog(logBuffer, tail)
            }
            coreState = CoreState.ERROR
            bootError = "configureAndStart failed (code $rc). Inspect Diagnostics logs or restart."
            appendHostLog("[host] configureAndStart failed rc=$rc")
            return
        }

        val gen = surfaceGeneration.incrementAndGet()
        currentSurface?.let { surface ->
            if (surface.isValid) {
                withContext(Dispatchers.IO) {
                    synchronized(surfaceLock) {
                        if (emuService === service &&
                            currentSurface === surface &&
                            surface.isValid &&
                            surfaceGeneration.get() == gen
                        ) {
                            safeEmuUnitCall { service.attachSurface(surface) }
                        }
                    }
                }
            }
        }
        if (emuService !== service) return
        withContext(Dispatchers.IO) {
            safeEmuUnitCall { service.setHold(holdLocked) }
        }
        if (emuService !== service) return

        if (isActivityResumed) {
            coreState = CoreState.RUNNING
            appendHostLog("[host] emulation running")
        } else {
            val pauseRc = withContext(Dispatchers.IO) {
                safeEmuCall(EmuService.ERR_EIO) { service.pause() }
            }
            if (emuService !== service) return
            coreState = if (pauseRc == 0) CoreState.PAUSED else CoreState.RUNNING
            if (isActivityResumed && coreState == CoreState.PAUSED) {
                syncPauseResumeLocked()
            }
        }
    }

    private fun handleImport(uri: Uri, kind: ImportKind) {
        if (isBusy) return
        activityScope.launch {
            lifecycleMutex.withLock {
                isBusy = true
                busyLabel = when (kind) {
                    ImportKind.OSOS -> "Validating & importing osos_decrypted.bin…"
                    ImportKind.DISK_IMAGE -> "Validating & importing base_disk.img…"
                    ImportKind.IPSW -> "Extracting .ipsw & building 4K base_disk.img…"
                }
                statusMessage = null

                try {
                    val shouldResumeOnError = coreState == CoreState.RUNNING ||
                        coreState == CoreState.PAUSED ||
                        coreState == CoreState.STARTING ||
                        coreState == CoreState.BINDING
                    val hadService = emuService != null || isBound
                    if (hadService) {
                        appendHostLog("[host] stopping :emu before artifact import")
                        shutdownAndUnbindLocked()
                        delay(RESTART_KILL_WAIT_MS)
                    }

                    val displayName = withContext(Dispatchers.IO) { queryDisplayName(uri) }
                    val outcome = withContext(Dispatchers.IO) {
                        try {
                            contentResolver.openInputStream(uri)?.use { stream ->
                                when (kind) {
                                    ImportKind.OSOS -> artifactStore.importOsos(stream, displayName)
                                    ImportKind.DISK_IMAGE -> artifactStore.importDiskImage(stream, displayName)
                                    ImportKind.IPSW -> artifactStore.importIpsw(stream, displayName)
                                }
                            } ?: ImportOutcome.Error("Could not open selected document.")
                        } catch (e: IOException) {
                            ImportOutcome.Error(e.message ?: "Failed reading selected file.", e)
                        } catch (e: SecurityException) {
                            ImportOutcome.Error("Permission denied reading selected document.", e)
                        }
                    }

                    val ready = artifactStore.isReadyToBoot()
                    isReadyToBootState = ready

                    when (outcome) {
                        is ImportOutcome.Success -> {
                            manifestState = outcome.manifest
                            val warnText = outcome.warning
                            statusMessage = DrawerStatusMessage(
                                text = if (warnText != null) "${outcome.message}\n$warnText" else outcome.message,
                                isWarning = warnText != null,
                            )
                            appendHostLog("[import] ${outcome.message}")
                            if (warnText != null) {
                                appendHostLog("[import][warn] $warnText")
                            }

                            if (ready) {
                                startEmuLocked(showRestartStatus = false)
                            } else {
                                coreState = CoreState.MISSING_ARTIFACTS
                                bootError = null
                            }
                        }
                        is ImportOutcome.Error -> {
                            statusMessage = DrawerStatusMessage(outcome.message, isError = true)
                            appendHostLog("[import][err] ${outcome.message}")
                            if (!ready) {
                                coreState = CoreState.MISSING_ARTIFACTS
                                bootError = null
                            } else if (shouldResumeOnError) {
                                startEmuLocked(showRestartStatus = false)
                            }
                        }
                    }
                } finally {
                    isBusy = false
                    busyLabel = null
                }
            }
        }
    }

    private suspend fun startEmuLocked(showRestartStatus: Boolean) {
        coreState = CoreState.BINDING
        bootError = null
        val fresh = bindAndAwaitServiceLocked()
        if (fresh == null) {
            coreState = CoreState.ERROR
            bootError = "Timed out rebinding to :emu service."
            statusMessage = DrawerStatusMessage("Timed out rebinding to :emu service.", isError = true)
            return
        }
        bootIfReadyLocked(fresh)
        if (showRestartStatus && (coreState == CoreState.RUNNING || coreState == CoreState.PAUSED)) {
            statusMessage = DrawerStatusMessage("iPod restarted.")
        }
    }

    private suspend fun restartEmulator() {
        lifecycleMutex.withLock {
            val ready = artifactStore.isReadyToBoot()
            isReadyToBootState = ready
            if (!ready) {
                coreState = CoreState.MISSING_ARTIFACTS
                bootError = null
                return@withLock
            }

            isBusy = true
            busyLabel = "Restarting Classic 6G emulator…"
            try {
                appendHostLog("[host] restarting :emu process")
                shutdownAndUnbindLocked()
                delay(RESTART_KILL_WAIT_MS)
                startEmuLocked(showRestartStatus = true)
            } finally {
                isBusy = false
                busyLabel = null
            }
        }
    }

    private suspend fun resetOverlayAndRestart() {
        lifecycleMutex.withLock {
            isBusy = true
            busyLabel = "Resetting overlay.qcow2…"
            try {
                appendHostLog("[host] resetting overlay state")
                shutdownAndUnbindLocked()
                delay(RESTART_KILL_WAIT_MS)

                val ready = artifactStore.isReadyToBoot()
                isReadyToBootState = ready
                if (!ready) {
                    val deleted = withContext(Dispatchers.IO) { artifactStore.resetOverlay() }
                    coreState = CoreState.MISSING_ARTIFACTS
                    bootError = null
                    statusMessage = if (deleted) {
                        DrawerStatusMessage("Overlay cleared. Import firmware and disk image to boot.")
                    } else {
                        DrawerStatusMessage("Could not remove overlay.qcow2.", isError = true)
                    }
                    return@withLock
                }

                coreState = CoreState.BINDING
                bootError = null
                val fresh = bindAndAwaitServiceLocked()
                if (fresh == null) {
                    coreState = CoreState.ERROR
                    bootError = "Timed out rebinding to :emu service for overlay reset."
                    statusMessage = DrawerStatusMessage("Timed out rebinding for overlay reset.", isError = true)
                    return@withLock
                }

                val prefs = settings.preferences.value
                val reportJson = withContext(Dispatchers.IO) {
                    safeEmuCall("""{"ok":false,"error":${EmuService.ERR_EIO}}""") {
                        fresh.resetOverlay(
                            artifactStore.baseDiskFile.absolutePath,
                            artifactStore.overlayFile.absolutePath,
                            prefs.sha1Off,
                        )
                    }
                }
                appendHostLog("[overlay] $reportJson")
                val summary = formatOverlayReport(reportJson)
                statusMessage = DrawerStatusMessage(summary.first, isError = !summary.second)
                if (!summary.second) {
                    coreState = CoreState.ERROR
                    bootError = summary.first
                    return@withLock
                }

                bootIfReadyLocked(fresh)
            } finally {
                isBusy = false
                busyLabel = null
            }
        }
    }

    private suspend fun shutdownAndUnbindLocked() {
        surfaceGeneration.incrementAndGet()
        val existing = emuService
        emuService = null
        if (existing != null) {
            withContext(Dispatchers.IO) {
                synchronized(surfaceLock) {
                    safeEmuUnitCall { existing.detachSurface() }
                }
                safeEmuUnitCall { existing.shutdownAndKill() }
            }
        }
        unbindEmuServiceSafely()
    }

    private fun bindEmuService(autoStart: Boolean) {
        if (isBound) return
        suppressAutoStartOnConnect = !autoStart
        val intent = Intent(this, EmuService::class.java)
        isBound = bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private suspend fun bindAndAwaitServiceLocked(): IEmuService? {
        val deferred = CompletableDeferred<IEmuService?>()
        pendingBindDeferred = deferred
        suppressAutoStartOnConnect = true
        val intent = Intent(this, EmuService::class.java)
        isBound = bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        if (!isBound) {
            pendingBindDeferred = null
            suppressAutoStartOnConnect = false
            return null
        }
        val result = withTimeoutOrNull(BIND_TIMEOUT_MS) { deferred.await() }
        pendingBindDeferred = null
        suppressAutoStartOnConnect = false
        return result
    }

    private fun unbindEmuServiceSafely() {
        if (!isBound) return
        isBound = false
        try {
            unbindService(serviceConnection)
        } catch (_: IllegalArgumentException) {
            // Already unbound.
        }
    }

    private fun sendAttachSurface(surface: Surface) {
        val gen = surfaceGeneration.incrementAndGet()
        val service = emuService ?: return
        activityScope.launch(Dispatchers.IO) {
            synchronized(surfaceLock) {
                if (emuService !== service ||
                    currentSurface !== surface ||
                    !surface.isValid ||
                    surfaceGeneration.get() != gen
                ) {
                    return@synchronized
                }
                safeEmuUnitCall { service.attachSurface(surface) }
            }
        }
    }

    private fun sendDetachSurface() {
        surfaceGeneration.incrementAndGet()
        val service = emuService ?: return
        synchronized(surfaceLock) {
            if (emuService === service) {
                safeEmuUnitCall { service.detachSurface() }
            }
        }
    }

    private fun sendWheelScroll(deltaTicks: Int) {
        val service = emuService ?: return
        safeEmuUnitCall { service.wheelScroll(deltaTicks) }
    }

    private fun sendButtonEvent(buttonId: Int, pressed: Boolean) {
        val service = emuService ?: return
        safeEmuUnitCall { service.buttonEvent(buttonId, pressed) }
    }

    private fun sendHold(locked: Boolean) {
        val service = emuService ?: return
        safeEmuUnitCall { service.setHold(locked) }
    }

    private fun drainEmuLogsBlocking(): String {
        val service = emuService ?: return ""
        return safeEmuCall("") { service.drainLogs() }
    }

    private fun appendHostLog(line: String) {
        logBuffer = appendCappedLog(logBuffer, "$line\n")
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private inline fun safeEmuUnitCall(block: () -> Unit) {
        try {
            block()
        } catch (_: DeadObjectException) {
            // Expected briefly during :emu teardown/restart.
        } catch (_: RemoteException) {
            // Ignore transient Binder disconnects.
        }
    }

    private inline fun <T> safeEmuCall(fallback: T, block: () -> T): T {
        return try {
            block()
        } catch (_: DeadObjectException) {
            fallback
        } catch (_: RemoteException) {
            fallback
        }
    }

    private fun formatOverlayReport(json: String): Pair<String, Boolean> {
        return try {
            val obj = JSONObject(json)
            if (obj.optBoolean("ok", false)) {
                val fat = obj.optInt("patched_fat", 0)
                val h58 = obj.optInt("patched_hash58", 0)
                val sha1 = obj.optBoolean("sha1_off", false)
                "Overlay reset (sha1Off=$sha1, patched FAT=$fat, hash58=$h58)." to true
            } else {
                val err = obj.optInt("error", EmuService.ERR_EIO)
                "Overlay reset failed (code $err)." to false
            }
        } catch (_: Exception) {
            "Overlay reset returned unexpected response." to false
        }
    }

    private enum class ImportKind {
        OSOS,
        DISK_IMAGE,
        IPSW,
    }

    companion object {
        private const val RESTART_KILL_WAIT_MS = 250L
        private const val BIND_TIMEOUT_MS = 5_000L
    }
}
