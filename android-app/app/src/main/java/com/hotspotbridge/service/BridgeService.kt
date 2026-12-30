package com.hotspotbridge.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.hotspotbridge.R
import com.hotspotbridge.core.AudioOutputInfo
import com.hotspotbridge.core.AuthMode
import com.hotspotbridge.core.BridgeConstants
import com.hotspotbridge.core.BridgePreferences
import com.hotspotbridge.core.BridgeUiState
import com.hotspotbridge.core.DeviceSession
import com.hotspotbridge.core.ModuleContext
import com.hotspotbridge.core.ModuleRegistry
import com.hotspotbridge.core.NetworkUtils
import com.hotspotbridge.core.PendingPairRequest
import com.hotspotbridge.core.ScreenControlMode
import com.hotspotbridge.modules.audio.AudioOutModule
import com.hotspotbridge.modules.screen.ScreenCaptureService
import com.hotspotbridge.modules.screen.ScreenControlModule
import com.hotspotbridge.network.ControlServer
import com.hotspotbridge.security.AuthManager
import com.hotspotbridge.security.ControlCipher
import com.hotspotbridge.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Foreground Service hosting the TLS control plane, authentication manager,
 * pluggable module registry, and active modules (e.g. `audio_out`).
 */
class BridgeService : Service() {

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var prefs: BridgePreferences
    private lateinit var notificationManager: NotificationManager
    private lateinit var authManager: AuthManager
    private lateinit var moduleRegistry: ModuleRegistry
    private lateinit var audioOutModule: AudioOutModule
    private lateinit var screenControlModule: ScreenControlModule

    private var controlServer: ControlServer? = null
    private var monitorJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var isServerRunning = false

    inner class LocalBinder : Binder() {
        fun getService(): BridgeService = this@BridgeService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        prefs = BridgePreferences(this)
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannels()

        moduleRegistry = ModuleRegistry()
        audioOutModule = AudioOutModule()
        screenControlModule = ScreenControlModule()
        moduleRegistry.register(audioOutModule)
        moduleRegistry.register(screenControlModule)

        authManager = AuthManager(
            initialMode = prefs.authMode,
            initialPassword = prefs.customPassword,
            onSessionsChanged = { sessions ->
                moduleRegistry.notifySessionsChanged(sessions)
                updateServiceNotification()
            }
        )

        audioOutModule.setJitterBufferMs(prefs.jitterBufferMs)
        audioOutModule.setAutoJitterBuffer(prefs.autoJitterBuffer)
        audioOutModule.setLowLatencyMode(prefs.lowLatencyAudio)
        screenControlModule.setModePreference(prefs.screenControlMode)

        // Attach context so modules start/stop cleanly when sessions change.
        moduleRegistry.attachContext(object : ModuleContext {
            override val appContext: Context get() = applicationContext
            override val scope: CoroutineScope get() = serviceScope
            override val audioUdpPort: Int get() = prefs.audioUdpPort
            override val screenTcpPort: Int get() = prefs.screenTcpPort
            override val screenControlMode: ScreenControlMode get() = prefs.screenControlMode
            override val initialJitterBufferMs: Int get() = prefs.jitterBufferMs
            override fun getAuthorizedSessions(moduleId: String): List<DeviceSession> =
                authManager.getAuthorizedSessions(moduleId)

            override fun onModuleStateChanged(moduleId: String) {
                moduleRegistry.refreshDescriptors()
            }

            override fun onScreenProjectionConsentRequested() {
                showProjectionConsentNotification()
                _projectionConsentRequests.tryEmit(Unit)
            }
        })

        observeStateFlows()
        refreshNetworkState()
        screenControlModule.refreshCapabilityStatus(this)
        _uiState.update {
            it.copy(
                controlPort = prefs.controlPort,
                audioUdpPort = prefs.audioUdpPort,
                screenTcpPort = prefs.screenTcpPort,
                screenControlMode = prefs.screenControlMode,
                jitterBufferMs = prefs.jitterBufferMs,
                autoJitterBuffer = prefs.autoJitterBuffer,
                lowLatencyAudio = prefs.lowLatencyAudio,
                authMode = prefs.authMode,
                currentPin = authManager.currentPin.value,
                customPassword = prefs.customPassword,
                audioStats = it.audioStats.copy(
                    targetJitterBufferMs = prefs.jitterBufferMs,
                    autoJitterBuffer = prefs.autoJitterBuffer,
                    lowLatencyMode = prefs.lowLatencyAudio,
                    outputRouteLabel = AudioOutputInfo.describeOutput(this)
                )
            )
        }
        // Pre-load persisted identity fingerprint off the main thread.
        serviceScope.launch(Dispatchers.IO) {
            runCatching { ControlCipher.loadOrCreateFingerprint(this@BridgeService) }
                .onSuccess { fp ->
                    _uiState.update { it.copy(certFingerprint = fp) }
                }
                .onFailure { err ->
                    Log.e(TAG, "Failed to initialize identity: ${err.message}", err)
                    _uiState.update { it.copy(statusMessage = "Identity init error: ${err.message}") }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                prefs.shouldStayRunning = true
                startBridge()
            }
            ACTION_STOP -> {
                prefs.shouldStayRunning = false
                stopBridge(stopService = true)
            }
            ACTION_ACCEPT_PAIR -> {
                val requestId = intent.getStringExtra(EXTRA_REQUEST_ID)
                if (!requestId.isNullOrBlank()) resolvePairRequest(requestId, true)
            }
            ACTION_REJECT_PAIR -> {
                val requestId = intent.getStringExtra(EXTRA_REQUEST_ID)
                if (!requestId.isNullOrBlank()) resolvePairRequest(requestId, false)
            }
            null -> {
                // System restarted the sticky service after memory clear / kill
                if (prefs.shouldStayRunning && !isServerRunning) {
                    startBridge()
                } else if (!prefs.shouldStayRunning) {
                    stopSelf()
                }
            }
            else -> if (!isServerRunning) {
                prefs.shouldStayRunning = true
                startBridge()
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (prefs.shouldStayRunning) {
            scheduleRestart(delayMs = 1_000L)
        }
    }

    override fun onDestroy() {
        val shouldRestart = prefs.shouldStayRunning && isServerRunning
        stopBridge(stopService = false)
        serviceScope.cancel()
        if (shouldRestart) {
            scheduleRestart(delayMs = 1_500L)
        }
        super.onDestroy()
    }

    private fun scheduleRestart(delayMs: Long) {
        runCatching {
            val restartIntent = Intent(applicationContext, BridgeService::class.java).apply {
                action = ACTION_START
            }
            val pi = PendingIntent.getForegroundService(
                applicationContext,
                RESTART_REQUEST_CODE,
                restartIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + delayMs,
                pi
            )
            Log.i(TAG, "Scheduled BridgeService auto-restart in ${delayMs}ms")
        }.onFailure { err ->
            Log.w(TAG, "Failed to schedule BridgeService restart: ${err.message}")
        }
    }

    fun startBridge() {
        if (isServerRunning) return

        // Enter foreground immediately with explicit connectedDevice + mediaPlayback types
        // so Android 14+ / HyperOS keeps CPU, audio, and Wi-Fi active when the screen turns off.
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            SERVICE_NOTIFICATION_ID,
            buildServiceNotification("Starting AES-128 control server..."),
            fgsType
        )
        isServerRunning = true
        _uiState.update { it.copy(isRunning = true, statusMessage = "Starting...") }

        serviceScope.launch(Dispatchers.IO) {
            try {
                val fingerprint = ControlCipher.loadOrCreateFingerprint(this@BridgeService)
                val server = ControlServer(
                    port = prefs.controlPort,
                    audioUdpPort = prefs.audioUdpPort,
                    serverFingerprint = fingerprint,
                    authManager = authManager,
                    moduleRegistry = moduleRegistry,
                    scope = serviceScope,
                    onPairRequestCreated = { req -> showPairingNotification(req) },
                    onPairRequestDismissed = { reqId -> cancelPairingNotification(reqId) }
                )
                controlServer = server
                server.start()
                acquireLocks()
                refreshNetworkState()
                _uiState.update {
                    it.copy(
                        isRunning = true,
                        certFingerprint = fingerprint,
                        statusMessage = "Listening on port ${prefs.controlPort} (AES-128)"
                    )
                }
                startNetworkMonitor()
                updateServiceNotification()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start bridge: ${e.message}", e)
                isServerRunning = false
                releaseLocks()
                _uiState.update {
                    it.copy(
                        isRunning = false,
                        statusMessage = "Start failed: ${e.message}"
                    )
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    fun stopBridge(stopService: Boolean = true) {
        isServerRunning = false
        monitorJob?.cancel()
        monitorJob = null

        controlServer?.stop()
        controlServer = null

        authManager.revokeAll()
        moduleRegistry.stopAll()
        releaseLocks()

        _uiState.update {
            it.copy(
                isRunning = false,
                statusMessage = "Stopped"
            )
        }

        if (stopService) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    fun refreshNetworkState() {
        val candidates = NetworkUtils.listCandidateAddresses()
        val hotspot = NetworkUtils.detectHotspotAddress()
        _uiState.update {
            it.copy(
                hotspotIp = hotspot?.ipv4Address,
                hotspotInterface = hotspot?.interfaceName,
                candidateInterfaces = candidates
            )
        }
    }

    fun setAuthMode(mode: AuthMode) {
        prefs.authMode = mode
        authManager.setAuthMode(mode)
    }

    fun regeneratePin() {
        authManager.regeneratePin()
    }

    fun setCustomPassword(password: String) {
        prefs.customPassword = password
        authManager.setCustomPassword(password)
    }

    fun setJitterBufferMs(ms: Int, fromManualSlider: Boolean = false) {
        val clamped = ms.coerceIn(BridgeConstants.MIN_JITTER_BUFFER_MS, BridgeConstants.MAX_JITTER_BUFFER_MS)
        if (fromManualSlider && prefs.autoJitterBuffer) {
            prefs.autoJitterBuffer = false
            audioOutModule.setAutoJitterBuffer(false)
        }
        prefs.jitterBufferMs = clamped
        audioOutModule.setJitterBufferMs(clamped)
        _uiState.update {
            it.copy(
                jitterBufferMs = clamped,
                autoJitterBuffer = prefs.autoJitterBuffer
            )
        }
    }

    fun setAutoJitterBuffer(enabled: Boolean) {
        prefs.autoJitterBuffer = enabled
        audioOutModule.setAutoJitterBuffer(enabled)
        _uiState.update { it.copy(autoJitterBuffer = enabled) }
    }

    fun setLowLatencyAudio(enabled: Boolean) {
        prefs.lowLatencyAudio = enabled
        audioOutModule.setLowLatencyMode(enabled)
        _uiState.update { it.copy(lowLatencyAudio = enabled) }
    }

    fun setScreenControlMode(mode: ScreenControlMode) {
        prefs.screenControlMode = mode
        screenControlModule.setModePreference(mode)
        _uiState.update { it.copy(screenControlMode = mode) }
    }

    fun refreshCapabilities() {
        screenControlModule.refreshCapabilityStatus(this)
    }

    fun onMediaProjectionResult(resultCode: Int, data: Intent?) {
        notificationManager.cancel(PROJECTION_NOTIFICATION_ID)
        ScreenCaptureService.storeProjectionConsent(resultCode, data)
        if (ScreenCaptureService.hasProjectionConsent()) {
            screenControlModule.onProjectionConsentGranted(this)
        } else {
            screenControlModule.onProjectionConsentDenied(this)
        }
    }

    fun resolvePairRequest(requestId: String, accept: Boolean) {
        cancelPairingNotification(requestId)
        authManager.resolvePairRequest(requestId, accept)
    }

    fun revokeDevice(sessionId: String) {
        authManager.revokeSession(sessionId, notifyPeer = true)
    }

    fun toggleModulePermission(sessionId: String, moduleId: String, enabled: Boolean) {
        val updated = authManager.toggleModulePermission(sessionId, moduleId, enabled) ?: return
        val stateMsg = JSONObject()
            .put("type", "module_state")
            .put("module_id", moduleId)
            .put("enabled", enabled)
            .put("approved_modules", JSONArray(updated.approvedModules.sorted()))
            .toString()
        serviceScope.launch(Dispatchers.IO) {
            updated.sendMessage(stateMsg)
        }
    }

    private fun observeStateFlows() {
        serviceScope.launch {
            authManager.authMode.collect { mode ->
                _uiState.update { it.copy(authMode = mode) }
            }
        }
        serviceScope.launch {
            authManager.currentPin.collect { pin ->
                _uiState.update { it.copy(currentPin = pin) }
            }
        }
        serviceScope.launch {
            authManager.customPassword.collect { pwd ->
                _uiState.update { it.copy(customPassword = pwd) }
            }
        }
        serviceScope.launch {
            authManager.connectedSnapshots.collect { devices ->
                _uiState.update { it.copy(connectedDevices = devices) }
            }
        }
        serviceScope.launch {
            authManager.pendingRequests.collect { requests ->
                _uiState.update { it.copy(pendingRequests = requests) }
            }
        }
        serviceScope.launch {
            moduleRegistry.descriptors.collect { modules ->
                _uiState.update { it.copy(modules = modules) }
            }
        }
        serviceScope.launch {
            audioOutModule.stats.collect { stats ->
                _uiState.update {
                    it.copy(
                        audioStats = stats,
                        jitterBufferMs = if (stats.autoJitterBuffer) stats.targetJitterBufferMs else it.jitterBufferMs
                    )
                }
            }
        }
        serviceScope.launch {
            screenControlModule.stats.collect { stats ->
                _uiState.update { it.copy(screenStats = stats) }
            }
        }
    }

    private fun startNetworkMonitor() {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            while (isServerRunning) {
                refreshNetworkState()
                if (!audioOutModule.isRunning.value) {
                    val route = AudioOutputInfo.describeOutput(this@BridgeService)
                    _uiState.update {
                        it.copy(audioStats = it.audioStats.copy(outputRouteLabel = route))
                    }
                }
                delay(3_000L)
            }
        }
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HotspotBridge::BridgeLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "HotspotBridge::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    private fun createNotificationChannels() {
        val serviceChannel = NotificationChannel(
            CHANNEL_SERVICE,
            getString(R.string.notification_channel_service),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_service_desc)
            setShowBadge(false)
        }

        val pairingChannel = NotificationChannel(
            CHANNEL_PAIRING,
            getString(R.string.notification_channel_pairing),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.notification_channel_pairing_desc)
            enableVibration(true)
        }

        notificationManager.createNotificationChannel(serviceChannel)
        notificationManager.createNotificationChannel(pairingChannel)
    }

    private fun updateServiceNotification() {
        if (!isServerRunning) return
        val ip = _uiState.value.hotspotIp ?: "No hotspot IP"
        val deviceCount = authManager.getActiveSessions().size
        val summary = if (deviceCount == 0) {
            "$ip:${prefs.controlPort} • Waiting for devices"
        } else {
            "$ip:${prefs.controlPort} • $deviceCount connected"
        }
        notificationManager.notify(SERVICE_NOTIFICATION_ID, buildServiceNotification(summary))
    }

    private fun buildServiceNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, BridgeService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle("HotspotBridge Active")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, "Stop", stopPending)
            .build()
    }

    private fun showPairingNotification(request: PendingPairRequest) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            request.requestId.hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val acceptIntent = Intent(this, BridgeService::class.java).apply {
            action = ACTION_ACCEPT_PAIR
            putExtra(EXTRA_REQUEST_ID, request.requestId)
        }
        val acceptPending = PendingIntent.getService(
            this,
            request.requestId.hashCode() + 1,
            acceptIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val rejectIntent = Intent(this, BridgeService::class.java).apply {
            action = ACTION_REJECT_PAIR
            putExtra(EXTRA_REQUEST_ID, request.requestId)
        }
        val rejectPending = PendingIntent.getService(
            this,
            request.requestId.hashCode() + 2,
            rejectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val modules = request.requestedModules.joinToString(", ")
        val notification = NotificationCompat.Builder(this, CHANNEL_PAIRING)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle("Pair Request: ${request.deviceName}")
            .setContentText("${request.remoteIp} • Code ${request.verificationCode} • [$modules]")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "Device \"${request.deviceName}\" (${request.remoteIp}) wants access to: $modules.\n" +
                        "Verification code: ${request.verificationCode}"
                )
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(false)
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, "Reject", rejectPending)
            .addAction(0, "Accept", acceptPending)
            .build()

        notificationManager.notify(pairNotificationId(request.requestId), notification)
    }

    private fun cancelPairingNotification(requestId: String) {
        notificationManager.cancel(pairNotificationId(requestId))
    }

    private fun showProjectionConsentNotification() {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_REQUEST_PROJECTION, true)
        }
        val openPending = PendingIntent.getActivity(
            this,
            40,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_PAIRING)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle("Screen Capture Permission Needed")
            .setContentText("Tap to allow Standalone H.264 screen streaming for your approved session.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openPending)
            .build()
        notificationManager.notify(PROJECTION_NOTIFICATION_ID, notification)
    }

    private fun pairNotificationId(requestId: String): Int =
        PAIR_NOTIFICATION_BASE_ID + (requestId.hashCode() and 0x0FFF)

    companion object {
        private const val TAG = "BridgeService"
        private const val CHANNEL_SERVICE = "bridge_service"
        private const val CHANNEL_PAIRING = "bridge_pairing"
        private const val SERVICE_NOTIFICATION_ID = 1001
        private const val PROJECTION_NOTIFICATION_ID = 1003
        private const val PAIR_NOTIFICATION_BASE_ID = 2000
        private const val RESTART_REQUEST_CODE = 3001

        const val ACTION_START = "com.hotspotbridge.action.START"
        const val ACTION_STOP = "com.hotspotbridge.action.STOP"
        const val ACTION_ACCEPT_PAIR = "com.hotspotbridge.action.ACCEPT_PAIR"
        const val ACTION_REJECT_PAIR = "com.hotspotbridge.action.REJECT_PAIR"
        const val EXTRA_REQUEST_ID = "extra_request_id"
        const val EXTRA_REQUEST_PROJECTION = "extra_request_projection"

        private val _uiState = MutableStateFlow(BridgeUiState())
        val uiState: StateFlow<BridgeUiState> = _uiState.asStateFlow()

        private val _projectionConsentRequests = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val projectionConsentRequests: kotlinx.coroutines.flow.SharedFlow<Unit> = _projectionConsentRequests

        fun start(context: Context) {
            val intent = Intent(context, BridgeService::class.java).apply {
                action = ACTION_START
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, BridgeService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}

