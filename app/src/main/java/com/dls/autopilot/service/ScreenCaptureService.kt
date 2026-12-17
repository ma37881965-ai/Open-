package com.dls.autopilot.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.dls.autopilot.config.BotConfig
import com.dls.autopilot.engine.BotAction
import com.dls.autopilot.engine.BotDecisionEngine
import com.dls.autopilot.vision.PitchFrameState
import com.dls.autopilot.vision.ScreenState
import com.dls.autopilot.vision.VisionAnalyzer

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "ACTION_START_CAPTURE"
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_RESULT_DATA = "EXTRA_RESULT_DATA"
        private const val CHANNEL_ID = "dls_autopilot_channel"
        private const val NOTIFICATION_ID = 4041
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private lateinit var workerThread: HandlerThread
    private lateinit var workerHandler: Handler

    private lateinit var visionAnalyzer: VisionAnalyzer
    private val decisionEngine = BotDecisionEngine()

    private var lastFrameTimestamp = 0L
    private var sessionStartMs = 0L

    // 24/7 Watchdog state for freeze, pop-up & crash recovery
    private var lastFrameSignature = 0L
    private var lastProgressMs = 0L
    private var watchdogAttempts = 0

    override fun onCreate() {
        super.onCreate()
        workerThread = HandlerThread("DlsVisionWorker").apply { start() }
        workerHandler = Handler(workerThread.looper)
        sessionStartMs = System.currentTimeMillis()
        lastProgressMs = sessionStartMs
        visionAnalyzer = VisionAnalyzer(applicationContext)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START) {
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }

            if (resultCode == Activity.RESULT_OK && resultData != null) {
                val notification = buildNotification("DLS অটোপাইলট · Mini-Radar + OCR + 24/7 Watchdog সক্রিয়")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                setupProjection(resultCode, resultData)
                return START_STICKY
            }
        }
        stopSelf()
        return START_NOT_STICKY
    }

    private fun setupProjection(resultCode: Int, data: Intent) {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mgr.getMediaProjection(resultCode, data)

        val metrics = resources.displayMetrics
        val captureW = (metrics.widthPixels * BotConfig.CAPTURE_SCALE).toInt().coerceAtLeast(480)
        val captureH = (metrics.heightPixels * BotConfig.CAPTURE_SCALE).toInt().coerceAtLeast(270)

        imageReader = ImageReader.newInstance(captureW, captureH, PixelFormat.RGBA_8888, 2)
        imageReader?.setOnImageAvailableListener({ reader ->
            val now = System.currentTimeMillis()
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (now - lastFrameTimestamp < BotConfig.ANALYSIS_INTERVAL_MS) return@setOnImageAvailableListener
                if (shouldPauseForSafety(now)) return@setOnImageAvailableListener

                lastFrameTimestamp = now
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * captureW

                val bitmap = Bitmap.createBitmap(
                    captureW + rowPadding / pixelStride,
                    captureH,
                    Bitmap.Config.ARGB_8888
                )
                bitmap.copyPixelsFromBuffer(buffer)
                val cropped = Bitmap.createBitmap(bitmap, 0, 0, captureW, captureH)
                if (cropped != bitmap) bitmap.recycle()

                val frameState = visionAnalyzer.analyze(cropped)
                cropped.recycle()

                if (runWatchdogCheck(now, frameState)) {
                    return@setOnImageAvailableListener
                }

                val action = decisionEngine.decide(frameState)
                DlsAccessibilityService.instance?.executeBotAction(action)
            } finally {
                image.close()
            }
        }, workerHandler)

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "DlsAutoCapture",
            captureW,
            captureH,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            workerHandler
        )
    }

    private fun runWatchdogCheck(nowMs: Long, frame: PitchFrameState): Boolean {
        val signature = ((frame.ballX * 100).toInt().toLong() shl 20) or
            ((frame.playerX * 100).toInt().toLong() shl 10) or
            frame.screenState.ordinal.toLong()

        if (frame.screenState == ScreenState.IN_MATCH && signature != lastFrameSignature) {
            lastFrameSignature = signature
            lastProgressMs = nowMs
            watchdogAttempts = 0
            return false
        }

        // Prevent watchdog from backing out of Career menus while valid OCR menu buttons are being navigated
        if (frame.screenState != ScreenState.AD_OR_NETWORK_POPUP && frame.ocrTapX > 0f) {
            lastProgressMs = nowMs
            watchdogAttempts = 0
            return false
        }

        if (frame.screenState == ScreenState.AD_OR_NETWORK_POPUP) {
            val tapX = if (frame.ocrTapX > 0f) frame.ocrTapX else BotConfig.SKIP_AD_X
            val tapY = if (frame.ocrTapY > 0f) frame.ocrTapY else BotConfig.SKIP_AD_Y
            DlsAccessibilityService.instance?.executeBotAction(BotAction.WatchdogReset(tapX, tapY, useBackFallback = false))
            lastProgressMs = nowMs
            return true
        }

        if (nowMs - lastProgressMs >= BotConfig.WATCHDOG_TIMEOUT_MS) {
            watchdogAttempts++
            lastProgressMs = nowMs
            if (watchdogAttempts >= 3) {
                watchdogAttempts = 0
                relaunchDlsGame()
            } else {
                val tapX = if (frame.ocrTapX > 0f) frame.ocrTapX else BotConfig.SKIP_AD_X
                val tapY = if (frame.ocrTapY > 0f) frame.ocrTapY else BotConfig.SKIP_AD_Y
                DlsAccessibilityService.instance?.executeBotAction(
                    BotAction.WatchdogReset(tapX, tapY, useBackFallback = watchdogAttempts == 2)
                )
            }
            return true
        }
        return false
    }

    private fun relaunchDlsGame() {
        try {
            val launchIntent = packageManager.getLaunchIntentForPackage(BotConfig.DLS_PACKAGE_NAME)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            if (launchIntent != null) startActivity(launchIntent)
        } catch (_: Exception) {
            // Safe ignore if DLS is not installed on test device
        }
    }

    private fun shouldPauseForSafety(nowMs: Long): Boolean {
        val elapsedHours = (nowMs - sessionStartMs) / 3_600_000.0
        if (elapsedHours >= BotConfig.MAX_CONTINUOUS_HOURS) {
            stopSelf()
            return true
        }
        if (BotConfig.THERMAL_GUARD_ENABLED) {
            val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 320) ?: 320
            if (tempTenths > 420) return true // Pause above 42.0 C
        }
        return false
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "DLS Autopilot Service",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("DLS Autopilot")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        visionAnalyzer.close()
        workerThread.quitSafely()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
