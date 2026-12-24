package com.pongbot.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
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
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class BotForegroundService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val PREFS_NAME = "pong_bot_prefs"
        const val KEY_LAST_LOG = "last_log_name"
        private const val CHANNEL_ID = "pong_bot_channel"
        private const val NOTIF_ID = 101

        private const val SAFE_REFRESH_AGE_MS = 38_000L
        private const val FORCE_REFRESH_AGE_MS = 52_000L
        private const val MAX_LOG_LINES = 18_000
        private const val CSV_HEADER =
            "time,ball_x,ball_y,ball_area,vx,vy,target_x,paddle_x,paddle_w,finger_x,cap_w,cap_h,scan_ms,stroke_ms,hold_age_ms,cancels,bg_r,bg_g,bg_b,event"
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
    private var lastRefreshTimeSec = 0.0
    private var frameCounter = 0

    private val logLock = Any()
    private val logLines = ArrayDeque<String>(4096)
    private var sessionStartNano = 0L
    private var idleLoggedCount = 0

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
            .setContentTitle("Pong Bot v5 Active")
            .setContentText("Tap START to play, PAUSE to save log.")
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

    private fun syncOverlayMask() {
        val view = overlayView ?: return
        val tr = tracker ?: return
        if (view.width <= 0 || view.height <= 0) return
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val sx = capW.toFloat() / screenW.toFloat()
        val sy = capH.toFloat() / screenH.toFloat()
        val pad = 4
        val x0 = (loc[0] * sx).toInt() - pad
        val y0 = (loc[1] * sy).toInt() - pad
        val x1 = ((loc[0] + view.width) * sx).toInt() + pad
        val y1 = ((loc[1] + view.height) * sy).toInt() + pad
        tr.setOverlayExclusion(x0, y0, x1, y1)
    }

    private fun showFloatingOverlay() {
        if (overlayView != null) return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12, 6, 12, 6)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#DD1E1E24"))
                cornerRadius = 40f
            }
        }

        val btnToggle = Button(this).apply {
            text = "START"
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(20, 4, 20, 4)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2E7D32"))
                cornerRadius = 28f
            }
            setOnClickListener {
                botRunning = !botRunning
                tracker?.reset()
                if (botRunning) {
                    syncOverlayMask()
                    PongAccessibilityService.instance?.resetDiagnostics()
                    synchronized(logLock) {
                        logLines.clear()
                    }
                    sessionStartNano = System.nanoTime()
                    idleLoggedCount = 0
                    updateOverlayUI("v5 WAIT")
                } else {
                    PongAccessibilityService.instance?.releaseFinger()
                    saveLogToDownloadsAsync(clearAfter = true)
                    updateOverlayUI("v5 PAUSED")
                }
            }
        }

        val tvStatus = TextView(this).apply {
            text = "v5 READY"
            textSize = 11f
            setTextColor(Color.parseColor("#E0E0E0"))
            setPadding(14, 0, 14, 0)
        }

        val btnClose = Button(this).apply {
            text = "✕"
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(16, 4, 16, 4)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#C62828"))
                cornerRadius = 28f
            }
            setOnClickListener {
                saveLogToDownloadsSync(clearAfter = true)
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
            y = 6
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
                    container.post { syncOverlayMask() }
                    true
                }
                else -> false
            }
        }

        container.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            syncOverlayMask()
        }

        toggleBtn = btnToggle
        statusText = tvStatus
        overlayView = container
        windowManager.addView(container, params)
        container.post { syncOverlayMask() }
    }

    private fun updateOverlayUI(status: String) {
        uiHandler.post {
            toggleBtn?.apply {
                text = if (botRunning) "PAUSE" else "START"
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (botRunning) "#EF6C00" else "#2E7D32"))
                    cornerRadius = 28f
                }
            }
            statusText?.text = status
        }
    }

    private fun appendLogRow(
        tNano: Long,
        ball: BallTracker.Point?,
        tr: BallTracker,
        targetCapX: Float,
        paddleCapX: Float?,
        fingerCapX: Float,
        scanMs: Float,
        service: PongAccessibilityService,
        event: String
    ) {
        if (sessionStartNano == 0L) sessionStartNano = tNano
        val relSec = (tNano - sessionStartNano) / 1_000_000_000.0
        val bx = if (ball != null) String.format(Locale.US, "%.1f", ball.x) else "-1"
        val by = if (ball != null) String.format(Locale.US, "%.1f", ball.y) else "-1"
        val tx = if (targetCapX >= 0f) String.format(Locale.US, "%.1f", targetCapX) else "-1"
        val px = if (paddleCapX != null) String.format(Locale.US, "%.1f", paddleCapX) else "-1"
        val fx = if (fingerCapX >= 0f) String.format(Locale.US, "%.1f", fingerCapX) else "-1"

        val line = String.format(
            Locale.US,
            "%.4f,%s,%s,%d,%.0f,%.0f,%s,%s,%d,%s,%d,%d,%.1f,%d,%d,%d,%d,%d,%d,%s",
            relSec,
            bx,
            by,
            tr.lastBallArea,
            tr.lastVx,
            tr.lastVy,
            tx,
            px,
            tr.lastPaddleWidth,
            fx,
            capW,
            capH,
            scanMs,
            service.lastStrokeActualMs,
            service.currentHoldAgeMs(),
            service.cancelCount,
            tr.lastBgR,
            tr.lastBgG,
            tr.lastBgB,
            event
        )

        synchronized(logLock) {
            if (logLines.size >= MAX_LOG_LINES) {
                logLines.removeFirst()
            }
            logLines.addLast(line)
        }
    }

    private fun saveLogToDownloadsAsync(clearAfter: Boolean) {
        Thread {
            saveLogToDownloadsSync(clearAfter)
        }.start()
    }

    private fun saveLogToDownloadsSync(clearAfter: Boolean) {
        val snapshot: List<String>
        synchronized(logLock) {
            if (logLines.size < 20) return
            snapshot = ArrayList(logLines)
            if (clearAfter) logLines.clear()
        }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val filename = "pong_bot_v5_$stamp.csv"
        val sb = StringBuilder(snapshot.size * 85 + CSV_HEADER.length + 2)
        sb.append(CSV_HEADER).append('\n')
        for (row in snapshot) {
            sb.append(row).append('\n')
        }
        val payload = sb.toString().toByteArray(Charsets.UTF_8)

        var savedLabel: String? = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, filename)
                    put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { out ->
                        out.write(payload)
                    }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    savedLabel = "Downloads/$filename (${snapshot.size} rows)"
                }
            } else {
                val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                val f = File(dir, filename)
                f.writeBytes(payload)
                savedLabel = "${f.absolutePath} (${snapshot.size} rows)"
            }
        } catch (e: Exception) {
            savedLabel = null
            uiHandler.post {
                Toast.makeText(this, "Log save failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }

        if (savedLabel != null) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_LOG, savedLabel)
                .apply()

            uiHandler.post {
                Toast.makeText(this, "Saved $savedLabel", Toast.LENGTH_LONG).show()
                if (!botRunning) {
                    statusText?.text = "SAVED"
                }
            }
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
            val ball = tr.findBall(bytes, rowStride, pixelStride)

            frameCounter++
            var currentPaddleX: Float? = null
            if (frameCounter % 30 == 1) {
                val pad = tr.findPaddle(bytes, rowStride, pixelStride)
                if (pad != null) {
                    currentPaddleX = pad.x
                    detectedPaddleYNorm = (pad.y / capH.toFloat()).coerceIn(0.89f, 0.96f)
                }
            } else {
                currentPaddleX = tr.findPaddleFast(bytes, rowStride, pixelStride, detectedPaddleYNorm)
            }

            val scaleX = screenW.toFloat() / capW.toFloat()
            val fingerScreenX = service.lastFingerX
            val fingerCapX = if (fingerScreenX >= 0f) fingerScreenX / scaleX else -1f
            val scanMs = (System.nanoTime() - t0) / 1_000_000f

            if (ball == null) {
                if (nowSec - lastSeenTime > 0.65) {
                    service.releaseFinger()
                    tr.reset()
                    if (idleLoggedCount < 45) {
                        idleLoggedCount++
                        appendLogRow(t0, null, tr, -1f, currentPaddleX, fingerCapX, scanMs, service, "WAIT")
                    }
                    if (frameCounter % 15 == 0) updateOverlayUI("v5 WAIT")
                } else {
                    appendLogRow(t0, null, tr, -1f, currentPaddleX, fingerCapX, scanMs, service, "LOST")
                }
                return
            }

            lastSeenTime = nowSec
            if (abs(ball.x - lastBallX) + abs(ball.y - lastBallY) > 1.5f) {
                lastMovedTime = nowSec
                lastBallX = ball.x
                lastBallY = ball.y
            }

            if (nowSec - lastMovedTime > 0.55) {
                service.releaseFinger()
                tr.reset()
                if (idleLoggedCount < 45) {
                    idleLoggedCount++
                    appendLogRow(t0, ball, tr, -1f, currentPaddleX, fingerCapX, scanMs, service, "IDLE")
                }
                if (frameCounter % 15 == 0) updateOverlayUI("v5 IDLE")
                return
            }

            idleLoggedCount = 0
            tr.addSample(nowSec, ball)
            val targetCapX = tr.predictTargetX(detectedPaddleYNorm)

            val targetScreenX = targetCapX * scaleX
            val paddleScreenY = screenH * detectedPaddleYNorm

            var eventTag = "RUN"

            // Reset Android's 60-second continuous-gesture timer cleanly while ball heads UP
            val holdAgeMs = service.currentHoldAgeMs()
            val ballSafelyGoingUp = tr.lastVy < -20f && ball.y < capH * 0.65f
            val canRefreshNow = (nowSec - lastRefreshTimeSec) > 5.0
            if (canRefreshNow && (
                    (holdAgeMs > SAFE_REFRESH_AGE_MS && ballSafelyGoingUp) ||
                    holdAgeMs > FORCE_REFRESH_AGE_MS
                )
            ) {
                lastRefreshTimeSec = nowSec
                service.requestSafeRefresh(targetScreenX, paddleScreenY)
                eventTag = "SYNC"
                updateOverlayUI("SYNC")
            }

            service.movePaddleTo(targetScreenX, paddleScreenY)
            appendLogRow(t0, ball, tr, targetCapX, currentPaddleX, fingerCapX, scanMs, service, eventTag)

            if (frameCounter % 12 == 0) {
                val ms = scanMs.roundToInt()
                val c = service.cancelCount
                updateOverlayUI(if (c > 0) "v5 ${ms}ms C$c" else "v5 ${ms}ms")
            }
        } catch (_: Exception) {
        } finally {
            image.close()
        }
    }

    override fun onDestroy() {
        botRunning = false
        PongAccessibilityService.instance?.releaseFinger()
        saveLogToDownloadsSync(clearAfter = true)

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
