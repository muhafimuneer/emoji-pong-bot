package com.pongbot.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import kotlin.math.abs

class PongAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: PongAccessibilityService? = null
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var wantHold = false
    @Volatile private var desiredX = 500f
    @Volatile private var desiredY = 2000f
    @Volatile private var screenW = 1080f
    @Volatile private var screenH = 2400f

    private var holding = false
    private var currentX = 500f
    private var currentY = 2000f
    private var lastStroke: GestureDescription.StrokeDescription? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not needed; we only use this service to dispatch smooth touch gestures.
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

    fun movePaddleTo(targetX: Float, paddleY: Float, startXIfIdle: Float? = null) {
        val clampedX = targetX.coerceIn(2f, screenW - 2f)
        val clampedY = paddleY.coerceIn(2f, screenH - 2f)
        desiredX = clampedX
        desiredY = clampedY
        wantHold = true

        if (!holding) {
            val initX = (startXIfIdle ?: clampedX).coerceIn(2f, screenW - 2f)
            mainHandler.post {
                if (wantHold && !holding) {
                    currentX = initX
                    currentY = clampedY
                    lastStroke = null
                    holding = true
                    dispatchNextStroke()
                }
            }
        }
    }

    fun releaseFinger() {
        wantHold = false
        mainHandler.post {
            if (!holding && lastStroke != null) {
                finishStroke()
            }
        }
    }

    private fun finishStroke() {
        val stroke = lastStroke
        lastStroke = null
        holding = false
        if (stroke != null) {
            val path = Path().apply { moveTo(currentX, currentY) }
            try {
                val endStroke = stroke.continueStroke(path, 0L, 10L, false)
                val gesture = GestureDescription.Builder().addStroke(endStroke).build()
                dispatchGesture(gesture, null, null)
            } catch (_: Exception) {
            }
        }
    }

    private fun dispatchNextStroke() {
        if (!wantHold) {
            finishStroke()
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

        val durationMs = 22L
        val stroke = try {
            val prev = lastStroke
            if (prev == null) {
                GestureDescription.StrokeDescription(path, 0L, durationMs, true)
            } else {
                prev.continueStroke(path, 0L, durationMs, true)
            }
        } catch (_: Exception) {
            lastStroke = null
            holding = false
            return
        }

        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                currentX = nextX
                currentY = nextY
                lastStroke = stroke
                if (wantHold) {
                    dispatchNextStroke()
                } else {
                    finishStroke()
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                lastStroke = null
                holding = false
            }
        }, mainHandler)

        if (!dispatched) {
            lastStroke = null
            holding = false
        }
    }
}
