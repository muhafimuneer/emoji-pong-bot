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

        private const val STROKE_DURATION_MS = 20L
        private const val MIN_MOVE_PX = 2.0f
        private const val DITHER_PX = 3.0f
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
    @Volatile var lastFingerX = -1f
        private set
    @Volatile var lastStrokeActualMs = 0L
        private set

    // Accessed ONLY on mainHandler
    private var state = TouchState.IDLE
    private var currentX = 500f
    private var currentY = 2000f
    private var ditherDir = 1f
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
        lastStrokeActualMs = 0L
    }

    fun currentHoldAgeMs(): Long {
        val start = gestureStartMs
        if (isIdle || start == 0L) return 0L
        return SystemClock.uptimeMillis() - start
    }

    fun isHolding(): Boolean = !isIdle

    /**
     * Always starts new holds directly at [targetX] (game uses absolute touch X),
     * preventing backwards teleports to stale 50ms-old paddle positions.
     */
    fun movePaddleTo(targetX: Float, paddleY: Float) {
        val clampedX = targetX.coerceIn(6f, screenW - 6f)
        val clampedY = paddleY.coerceIn(6f, screenH - 6f)
        desiredX = clampedX
        desiredY = clampedY
        wantHold = true

        if (isIdle) {
            mainHandler.post {
                if (wantHold && state == TouchState.IDLE) {
                    startNewHold(clampedX, clampedY)
                }
            }
        }
    }

    fun requestSafeRefresh(regrabX: Float, paddleY: Float) {
        refreshX = regrabX.coerceIn(6f, screenW - 6f)
        refreshY = paddleY.coerceIn(6f, screenH - 6f)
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
        lastFingerX = initX
        lastStroke = null
        gestureStartMs = SystemClock.uptimeMillis()
        dispatchNextStroke()
    }

    private fun goIdle() {
        lastStroke = null
        gestureStartMs = 0L
        lastFingerX = -1f
        state = TouchState.IDLE
        isIdle = true
    }

    /**
     * Guarantees every continuation Path has strictly non-zero length (>= 2px).
     * Android/Samsung cancels continueStroke() whenever Path length is 0.
     */
    private fun ensureNonZeroX(fromX: Float, targetX: Float): Float {
        if (abs(targetX - fromX) >= MIN_MOVE_PX) return targetX
        var candidate = fromX + ditherDir * DITHER_PX
        if (candidate < 6f || candidate > screenW - 6f) {
            ditherDir = -ditherDir
            candidate = (fromX + ditherDir * DITHER_PX).coerceIn(6f, screenW - 6f)
        }
        ditherDir = -ditherDir
        return candidate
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

        val endX = ensureNonZeroX(currentX, currentX)
        val path = Path().apply {
            moveTo(currentX, currentY)
            lineTo(endX, currentY)
        }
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
                    startNewHold(desiredX.coerceIn(6f, screenW - 6f), desiredY.coerceIn(6f, screenH - 6f))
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

        val targetX = desiredX.coerceIn(6f, screenW - 6f)
        val nextY = desiredY.coerceIn(6f, screenH - 6f)
        val actualNextX = ensureNonZeroX(currentX, targetX)

        val path = Path().apply {
            moveTo(currentX, currentY)
            lineTo(actualNextX, nextY)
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

        val dispatchT0 = SystemClock.uptimeMillis()
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                lastStrokeActualMs = SystemClock.uptimeMillis() - dispatchT0
                currentX = actualNextX
                currentY = nextY
                lastFingerX = actualNextX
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
