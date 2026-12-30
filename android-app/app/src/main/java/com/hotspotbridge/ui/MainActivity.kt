package com.hotspotbridge.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hotspotbridge.service.BridgeService
import com.hotspotbridge.ui.theme.HotspotBridgeTheme

class MainActivity : ComponentActivity() {

    private var bridgeService by mutableStateOf<BridgeService?>(null)
    private var bound = false
    private var pendingProjectionResult: Pair<Int, Intent?>? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Foreground service works either way; user controls notification prompt visibility. */ }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val svc = bridgeService
        if (svc != null) {
            svc.onMediaProjectionResult(result.resultCode, result.data)
        } else {
            pendingProjectionResult = result.resultCode to result.data
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val svc = (service as? BridgeService.LocalBinder)?.getService()
            bridgeService = svc
            bound = true
            svc?.refreshCapabilities()
            pendingProjectionResult?.let { (code, data) ->
                pendingProjectionResult = null
                svc?.onMediaProjectionResult(code, data)
            }
            if (intent?.getBooleanExtra(BridgeService.EXTRA_REQUEST_PROJECTION, false) == true) {
                intent?.removeExtra(BridgeService.EXTRA_REQUEST_PROJECTION)
                launchMediaProjectionPrompt()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bridgeService = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()

        setContent {
            HotspotBridgeTheme {
                val state by BridgeService.uiState.collectAsStateWithLifecycle()
                LaunchedEffect(Unit) {
                    BridgeService.projectionConsentRequests.collect {
                        launchMediaProjectionPrompt()
                    }
                }
                HotspotBridgeScreen(
                    state = state,
                    onToggleService = {
                        if (state.isRunning) {
                            BridgeService.stop(this)
                        } else {
                            BridgeService.start(this)
                        }
                    },
                    onRefreshNetwork = {
                        bridgeService?.refreshNetworkState()
                        bridgeService?.refreshCapabilities()
                    },
                    onSetAuthMode = { mode -> bridgeService?.setAuthMode(mode) },
                    onRegeneratePin = { bridgeService?.regeneratePin() },
                    onSavePassword = { pwd -> bridgeService?.setCustomPassword(pwd) },
                    onJitterBufferChange = { ms -> bridgeService?.setJitterBufferMs(ms, fromManualSlider = true) },
                    onAutoJitterBufferChange = { enabled -> bridgeService?.setAutoJitterBuffer(enabled) },
                    onLowLatencyAudioChange = { enabled -> bridgeService?.setLowLatencyAudio(enabled) },
                    onScreenControlModeChange = { mode -> bridgeService?.setScreenControlMode(mode) },
                    onOpenAccessibilitySettings = {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    onRequestProjectionConsent = { launchMediaProjectionPrompt() },
                    onAcceptPair = { reqId -> bridgeService?.resolvePairRequest(reqId, true) },
                    onRejectPair = { reqId -> bridgeService?.resolvePairRequest(reqId, false) },
                    onRevokeDevice = { sessionId -> bridgeService?.revokeDevice(sessionId) },
                    onToggleModulePermission = { sessionId, moduleId, enabled ->
                        bridgeService?.toggleModulePermission(sessionId, moduleId, enabled)
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        bridgeService?.refreshCapabilities()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(BridgeService.EXTRA_REQUEST_PROJECTION, false)) {
            launchMediaProjectionPrompt()
        }
    }

    private fun launchMediaProjectionPrompt() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, BridgeService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        if (bound) {
            unbindService(serviceConnection)
            bound = false
        }
        bridgeService = null
        super.onStop()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}

