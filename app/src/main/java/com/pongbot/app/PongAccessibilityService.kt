package com.pongbot.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import kotlin.math.abs

class PongAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: PongAccessibilityService? = null
            private set

        // Proven reliable duration (~1.2 frames on 60Hz) — prevents Samsung gesture cancellations
        private const val STROKE_DURATION_MS = 20L
    }

    private enum class TouchState { IDLE, HOLDING, REFRESHING }

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var wantHold = false
    @Volatile private var desiredX = 500f
    @Volatile private var desiredY = 2000f
    @Volatile private var screenW = 1080f
    @Volatile private var screenH = 2400f
    @Volatile private var gestureStartMs = 0L
    @Volatile private var isIdle = true
    @Volatile private var refreshRequested = false
    @Volatile private var refreshX = 500f
    @Volatile private var refreshY = 2000f
    @Volatile var cancelCount = 0
        private set

    // Accessed ONLY on mainHandler
    private var state = TouchState.IDLE
    private var currentX = 500f
    private var currentY = 2000f
    private var lastStroke: GestureDescription.StrokeDescription? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    }

    override fun onInterrupt() {
        releaseFinger()
    }

    override fun onDestroy() {
        releaseFinger()
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun setScreenSize(w: Int, h: Int) {
        screenW = w.toFloat().coerceAtLeast(100f)
        screenH = h.toFloat().coerceAtLeast(100f)
    }

    fun resetDiagnostics() {
        cancelCount = 0
    }

    fun currentHoldAgeMs(): Long {
        val start = gestureStartMs
        if (isIdle || start == 0L) return 0L
        return SystemClock.uptimeMillis() - start
    }

    fun isHolding(): Boolean = !isIdle

    fun movePaddleTo(targetX: Float, paddleY: Float, startXIfIdle: Float? = null) {
        val clampedX = targetX.coerceIn(2f, screenW - 2f)
        val clampedY = paddleY.coerceIn(2f, screenH - 2f)
        desiredX = clampedX
        desiredY = clampedY
        wantHold = true

        // Only post a start request when truly IDLE; never collide with HOLDING or REFRESHING
        if (isIdle) {
            val initX = (startXIfIdle ?: clampedX).coerceIn(2f, screenW - 2f)
            mainHandler.post {
                if (wantHold && state == TouchState.IDLE) {
                    startNewHold(initX, clampedY)
                }
            }
        }
    }

    /**
     * Race-free touch refresh: flags the currently running stroke to lift cleanly
     * inside its own onCompleted callback, then immediately re-touch at [regrabX].
     * Guarantees zero overlapping dispatchGesture() calls.
     */
    fun requestSafeRefresh(regrabX: Float, paddleY: Float) {
        refreshX = regrabX.coerceIn(2f, screenW - 2f)
        refreshY = paddleY.coerceIn(2f, screenH - 2f)
        refreshRequested = true
    }

    fun releaseFinger() {
        wantHold = false
        refreshRequested = false
        mainHandler.post {
            if (state == TouchState.IDLE && lastStroke != null) {
                finishStroke(restartAfter = false)
            }
        }
    }

    private fun startNewHold(initX: Float, initY: Float) {
        state = TouchState.HOLDING
        isIdle = false
        currentX = initX
        currentY = initY
        lastStroke = null
        gestureStartMs = SystemClock.uptimeMillis()
        dispatchNextStroke()
    }

    private fun goIdle() {
        lastStroke = null
        gestureStartMs = 0L
        state = TouchState.IDLE
        isIdle = true
    }

    private fun finishStroke(restartAfter: Boolean) {
        val stroke = lastStroke
        lastStroke = null
        gestureStartMs = 0L

        if (stroke == null) {
            if (restartAfter && wantHold) {
                startNewHold(refreshX, refreshY)
            } else {
                goIdle()
            }
            return
        }

        val path = Path().apply { moveTo(currentX, currentY) }
        val endStroke = try {
            stroke.continueStroke(path, 0L, 6L, false)
        } catch (_: Exception) {
            if (restartAfter && wantHold) startNewHold(refreshX, refreshY) else goIdle()
            return
        }

        val gesture = GestureDescription.Builder().addStroke(endStroke).build()
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                afterLift(restartAfter)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                afterLift(restartAfter)
            }
        }, mainHandler)

        if (!dispatched) {
            afterLift(restartAfter)
        }
    }

    private fun afterLift(restartAfter: Boolean) {
        if (restartAfter && wantHold) {
            mainHandler.postDelayed({
                if (wantHold && state == TouchState.REFRESHING) {
                    startNewHold(refreshX, refreshY)
                } else {
                    goIdle()
                }
            }, 15L)
        } else {
            goIdle()
        }
    }

    private fun dispatchNextStroke() {
        if (!wantHold) {
            state = TouchState.REFRESHING
            finishStroke(restartAfter = false)
            return
        }

        if (refreshRequested) {
            refreshRequested = false
            state = TouchState.REFRESHING
            finishStroke(restartAfter = true)
            return
        }

        val nextX = desiredX.coerceIn(2f, screenW - 2f)
        val nextY = desiredY.coerceIn(2f, screenH - 2f)

        val path = Path().apply {
            moveTo(currentX, currentY)
            if (abs(nextX - currentX) > 0.5f || abs(nextY - currentY) > 0.5f) {
                lineTo(nextX, nextY)
            }
        }

        val stroke = try {
            val prev = lastStroke
            if (prev == null) {
                GestureDescription.StrokeDescription(path, 0L, STROKE_DURATION_MS, true)
            } else {
                prev.continueStroke(path, 0L, STROKE_DURATION_MS, true)
            }
        } catch (_: Exception) {
            goIdle()
            return
        }

        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                currentX = nextX
                currentY = nextY
                lastStroke = stroke
                dispatchNextStroke()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                cancelCount++
                goIdle()
            }
        }, mainHandler)

        if (!dispatched) {
            goIdle()
        }
    }
}
