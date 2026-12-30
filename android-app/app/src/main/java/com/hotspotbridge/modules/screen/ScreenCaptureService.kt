package com.hotspotbridge.modules.screen

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.hotspotbridge.R
import com.hotspotbridge.core.BridgeConstants
import com.hotspotbridge.ui.MainActivity
import kotlin.math.min

/**
 * Dedicated `mediaProjection` foreground service required by Android 10–14+
 * to capture the screen and stream hardware-encoded H.264 in Standalone mode.
 *
 * Started ONLY after explicit user consent via `MediaProjectionManager` and
 * torn down immediately on Revoke, permission toggle off, or Stop.
 */
class ScreenCaptureService : Service() {

    private var projection: MediaProjection? = null
    private var streamServer: H264StreamServer? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system/user")
            stopCapture()
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val port = intent.getIntExtra(EXTRA_PORT, BridgeConstants.DEFAULT_SCREEN_TCP_PORT)
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, pendingResultCode)
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                } ?: pendingResultData

                val notif = buildNotification("Preparing H.264 screen stream...")
                val startedFg = try {
                    ServiceCompat.startForeground(
                        this,
                        NOTIFICATION_ID,
                        notif,
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                        } else {
                            0
                        }
                    )
                    true
                } catch (se: SecurityException) {
                    Log.e(TAG, "MediaProjection FGS permission not active (consent expired/missing): ${se.message}")
                    false
                }

                // Android 14+ tokens are single-use: consume immediately so stale tokens are never reused.
                clearProjectionConsent()

                if (startedFg && resultCode == Activity.RESULT_OK && resultData != null) {
                    startCapture(resultCode, resultData, port)
                } else {
                    Log.w(TAG, "Cannot start ScreenCaptureService without valid MediaProjection consent")
                    onConsentInvalidatedCallback?.invoke()
                    stopCapture()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }

            ACTION_STOP -> {
                stopCapture()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    private fun startCapture(resultCode: Int, resultData: Intent, port: Int) {
        stopCapture()
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("getMediaProjection returned null")
            mp.registerCallback(projectionCallback, null)
            projection = mp

            val (encW, encH, dpi) = computeTargetGeometry()
            val server = H264StreamServer(
                port = port,
                width = encW,
                height = encH,
                densityDpi = dpi,
                projection = mp,
                authorizeClient = { ip, token -> authCallback?.invoke(ip, token) == true },
                onStatsUpdate = { streaming, kbps, fps, w, h ->
                    statsCallback?.invoke(streaming, kbps, fps, w, h, port)
                    val label = if (streaming) {
                        "Streaming ${w}×${h} • ${fps} fps • ${kbps} kbps"
                    } else {
                        "Waiting for authenticated viewer on :$port"
                    }
                    updateNotification(label)
                }
            )
            streamServer = server
            server.start()
            isRunning = true
            updateNotification("Waiting for authenticated viewer on :$port")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start screen capture: ${e.message}", e)
            stopCapture()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopCapture() {
        isRunning = false
        streamServer?.stop()
        streamServer = null
        projection?.let {
            runCatching { it.unregisterCallback(projectionCallback) }
            runCatching { it.stop() }
        }
        projection = null
        statsCallback?.invoke(false, 0, 0, 0, 0, 0)
    }

    private fun computeTargetGeometry(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        val rawW = dm.widthPixels.coerceAtLeast(320)
        val rawH = dm.heightPixels.coerceAtLeast(320)
        val maxShort = BridgeConstants.SCREEN_DEFAULT_WIDTH.toFloat()
        val shortSide = min(rawW, rawH).toFloat()
        val scale = if (shortSide > maxShort) maxShort / shortSide else 1f
        val encW = ((rawW * scale).toInt() and 1.inv()).coerceAtLeast(320)
        val encH = ((rawH * scale).toInt() and 1.inv()).coerceAtLeast(320)
        return Triple(encW, encH, dm.densityDpi.coerceAtLeast(160))
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_screen),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_screen_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            30,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            31,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle("HotspotBridge Screen Streaming")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, "Stop", stopPending)
            .build()
    }

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "bridge_screen_capture"
        private const val NOTIFICATION_ID = 1002

        const val ACTION_START = "com.hotspotbridge.screen.START"
        const val ACTION_STOP = "com.hotspotbridge.screen.STOP"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var pendingResultCode: Int = Activity.RESULT_CANCELED
        @Volatile
        private var pendingResultData: Intent? = null

        @Volatile
        var authCallback: ((remoteIp: String, token: String) -> Boolean)? = null
        @Volatile
        var statsCallback: ((streaming: Boolean, kbps: Int, fps: Int, width: Int, height: Int, port: Int) -> Unit)? = null
        @Volatile
        var onConsentInvalidatedCallback: (() -> Unit)? = null

        fun hasProjectionConsent(): Boolean =
            pendingResultCode == Activity.RESULT_OK && pendingResultData != null

        fun storeProjectionConsent(resultCode: Int, data: Intent?) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                pendingResultCode = resultCode
                pendingResultData = data
            } else {
                clearProjectionConsent()
            }
        }

        fun clearProjectionConsent() {
            pendingResultCode = Activity.RESULT_CANCELED
            pendingResultData = null
        }

        fun start(context: Context, port: Int) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_PORT, port)
                putExtra(EXTRA_RESULT_CODE, pendingResultCode)
                putExtra(EXTRA_RESULT_DATA, pendingResultData)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}

