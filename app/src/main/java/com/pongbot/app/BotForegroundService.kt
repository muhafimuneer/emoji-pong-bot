package com.pongbot.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

class BotForegroundService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "pong_bot_channel"
        private const val NOTIF_ID = 101

        // Proactively refresh continuous touch well before Android's 60s hard limit
        private const val SAFE_REFRESH_AGE_MS = 25_000L
        private const val FORCE_REFRESH_AGE_MS = 48_000L
    }

    private lateinit var windowManager: WindowManager
    private var overlayView: View? = null
    private var toggleBtn: Button? = null
    private var statusText: TextView? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var visionThread: HandlerThread? = null
    private var visionHandler: Handler? = null
    private val uiHandler = Handler(Looper.getMainLooper())

    private var screenW = 1080
    private var screenH = 2400
    private var capW = 270
    private var capH = 600
    private var tracker: BallTracker? = null
    private var pixelBuffer: ByteArray? = null

    @Volatile private var botRunning = false
    private var lastSeenTime = 0.0
    private var lastMovedTime = 0.0
    private var lastBallX = 0f
    private var lastBallY = 0f
    private var detectedPaddleYNorm = BallTracker.PADDLE_Y_DEFAULT
    private var lastPaddleXCap: Float? = null
    private var lastRefreshTimeSec = 0.0
    private var paddleStuckSinceSec = 0.0
    private var lastObservedPaddleX = -1f
    private var frameCounter = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        initScreenMetrics()
        showFloatingOverlay()
        startCapture(resultCode, resultData)

        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Pong Bot Overlay",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Pong Bot v2 Active")
            .setContentText("Use the floating START button on screen.")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun initScreenMetrics() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            screenW = bounds.width()
            screenH = bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            screenW = dm.widthPixels
            screenH = dm.heightPixels
        }

        capW = (screenW / 4).coerceAtLeast(180)
        capH = (screenH / 4).coerceAtLeast(320)
        tracker = BallTracker(capW, capH)
        PongAccessibilityService.instance?.setScreenSize(screenW, screenH)
    }

    private fun showFloatingOverlay() {
        if (overlayView != null) return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 10, 16, 10)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#DD1E1E24"))
                cornerRadius = 48f
            }
        }

        val btnToggle = Button(this).apply {
            text = "START"
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(24, 6, 24, 6)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2E7D32"))
                cornerRadius = 32f
            }
            setOnClickListener {
                botRunning = !botRunning
                tracker?.reset()
                paddleStuckSinceSec = 0.0
                if (!botRunning) {
                    PongAccessibilityService.instance?.releaseFinger()
                }
                updateOverlayUI(if (botRunning) "WAIT" else "PAUSED")
            }
        }

        val tvStatus = TextView(this).apply {
            text = "v2 PAUSED"
            textSize = 11f
            setTextColor(Color.parseColor("#E0E0E0"))
            setPadding(18, 0, 18, 0)
        }

        val btnClose = Button(this).apply {
            text = "✕"
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(18, 6, 18, 6)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#C62828"))
                cornerRadius = 32f
            }
            setOnClickListener {
                stopSelf()
            }
        }

        container.addView(btnToggle)
        container.addView(tvStatus)
        container.addView(btnClose)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = 18
        }

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        tvStatus.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initX + (event.rawX - touchX).toInt()
                    params.y = initY + (event.rawY - touchY).toInt()
                    windowManager.updateViewLayout(container, params)
                    true
                }
                else -> false
            }
        }

        toggleBtn = btnToggle
        statusText = tvStatus
        overlayView = container
        windowManager.addView(container, params)
    }

    private fun updateOverlayUI(status: String) {
        uiHandler.post {
            toggleBtn?.apply {
                text = if (botRunning) "PAUSE" else "START"
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (botRunning) "#EF6C00" else "#2E7D32"))
                    cornerRadius = 32f
                }
            }
            statusText?.text = status
        }
    }

    private fun startCapture(resultCode: Int, resultData: Intent) {
        val thread = HandlerThread("PongVision").apply { start() }
        visionThread = thread
        val handler = Handler(thread.looper)
        visionHandler = handler

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpm.getMediaProjection(resultCode, resultData)
        mediaProjection = projection

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, handler)

        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ r -> processLatestFrame(r) }, handler)

        val dpi = resources.displayMetrics.densityDpi
        virtualDisplay = projection.createVirtualDisplay(
            "PongBotCapture",
            capW,
            capH,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun processLatestFrame(reader: ImageReader) {
        val image = reader.acquireLatestImage() ?: return
        try {
            if (!botRunning) return

            val service = PongAccessibilityService.instance
            if (service == null) {
                updateOverlayUI("NO ACC")
                return
            }
            service.setScreenSize(screenW, screenH)

            val t0 = System.nanoTime()
            val plane = image.planes[0]
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val size = buffer.remaining()

            var bytes = pixelBuffer
            if (bytes == null || bytes.size < size) {
                bytes = ByteArray(size)
                pixelBuffer = bytes
            }
            buffer.get(bytes, 0, size)

            val tr = tracker ?: return
            val nowSec = t0 / 1_000_000_000.0
            val ball = tr.findBall(bytes, rowStride, pixelStride, nowSec)

            // Re-scan paddle vertical row occasionally, and read paddle X every frame (<0.05ms)
            frameCounter++
            if (frameCounter % 30 == 1 || lastPaddleXCap == null) {
                val pad = tr.findPaddle(bytes, rowStride, pixelStride)
                if (pad != null) {
                    lastPaddleXCap = pad.x
                    detectedPaddleYNorm = (pad.y / capH.toFloat()).coerceIn(0.89f, 0.96f)
                }
            } else {
                val px = tr.findPaddleFast(bytes, rowStride, pixelStride, detectedPaddleYNorm)
                if (px != null) {
                    lastPaddleXCap = px
                }
            }

            if (ball == null) {
                if (nowSec - lastSeenTime > 0.65) {
                    service.releaseFinger()
                    tr.reset()
                    paddleStuckSinceSec = 0.0
                    if (frameCounter % 15 == 0) updateOverlayUI("WAIT")
                } else if (frameCounter % 6 == 0) {
                    updateOverlayUI("LOST")
                }
                return
            }

            lastSeenTime = nowSec
            if (abs(ball.x - lastBallX) + abs(ball.y - lastBallY) > 1.2f) {
                lastMovedTime = nowSec
                lastBallX = ball.x
                lastBallY = ball.y
            }

            if (nowSec - lastMovedTime > 0.55) {
                service.releaseFinger()
                tr.reset()
                paddleStuckSinceSec = 0.0
                if (frameCounter % 15 == 0) updateOverlayUI("IDLE")
                return
            }

            tr.addSample(nowSec, ball)
            val targetCapX = tr.predictTargetX(detectedPaddleYNorm)

            val scaleX = screenW.toFloat() / capW.toFloat()
            val targetScreenX = targetCapX * scaleX
            val paddleScreenY = screenH * detectedPaddleYNorm
            val actualPaddleCapX = lastPaddleXCap
            val startScreenX = actualPaddleCapX?.let { it * scaleX }

            // 1. Prevent Android's 60-second GestureDescription hard cutoff by safely refreshing
            //    the hold while the ball is heading UP away from the paddle.
            val holdAgeMs = service.currentHoldAgeMs()
            val ballSafelyGoingUp = tr.lastVy < -25f && ball.y < capH * 0.70f
            val canRefreshNow = (nowSec - lastRefreshTimeSec) > 3.0
            if (canRefreshNow && (
                    (holdAgeMs > SAFE_REFRESH_AGE_MS && ballSafelyGoingUp) ||
                    holdAgeMs > FORCE_REFRESH_AGE_MS
                )
            ) {
                lastRefreshTimeSec = nowSec
                paddleStuckSinceSec = 0.0
                service.refreshTouchAt(startScreenX ?: targetScreenX, paddleScreenY)
                updateOverlayUI("SYNC")
                return
            }

            // 2. Closed-loop stuck-paddle detector: if the paddle ever stops responding
            //    far from target, immediately re-grab at its actual observed position.
            if (actualPaddleCapX != null && service.isHolding()) {
                val paddleMoved = abs(actualPaddleCapX - lastObservedPaddleX)
                val distFromTarget = abs(actualPaddleCapX - targetCapX)
                if (paddleMoved < 2.5f && distFromTarget > capW * 0.16f) {
                    if (paddleStuckSinceSec == 0.0) paddleStuckSinceSec = nowSec
                    if ((nowSec - paddleStuckSinceSec) > 0.22 && canRefreshNow) {
                        lastRefreshTimeSec = nowSec
                        paddleStuckSinceSec = 0.0
                        service.refreshTouchAt(actualPaddleCapX * scaleX, paddleScreenY)
                        updateOverlayUI("REGRAB")
                        return
                    }
                } else {
                    paddleStuckSinceSec = 0.0
                }
                lastObservedPaddleX = actualPaddleCapX
            }

            service.movePaddleTo(targetScreenX, paddleScreenY, startScreenX)

            if (frameCounter % 12 == 0) {
                val ms = (System.nanoTime() - t0) / 1_000_000L
                updateOverlayUI("v2 ${ms}ms")
            }
        } catch (_: Exception) {
        } finally {
            image.close()
        }
    }

    override fun onDestroy() {
        botRunning = false
        PongAccessibilityService.instance?.releaseFinger()

        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        overlayView = null

        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        try { visionThread?.quitSafely() } catch (_: Exception) {}

        super.onDestroy()
    }
}
