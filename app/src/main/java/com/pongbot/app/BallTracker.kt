package com.pongbot.app

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class BallTracker(
    private val width: Int,
    private val height: Int
) {
    companion object {
        // Real top wall bounce is at ~0.026 (just below status bar); UI corners are masked individually
        const val PLAY_TOP = 0.028f
        const val PLAY_BOTTOM = 0.895f
        const val TOP_BOUNCE_Y = 0.026f
        const val LEFT_WALL_X = 0.036f
        const val RIGHT_WALL_X = 0.964f
        const val PADDLE_Y_DEFAULT = 0.922f
        const val DIFF_THRESH = 45
        const val MIN_BALL_AREA = 10
        const val MAX_BALL_AREA = 150
    }

    data class Point(val x: Float, val y: Float)
    private data class Sample(val t: Double, val x: Float, val y: Float)

    private val step = 2
    private val topRow = (height * PLAY_TOP).toInt().coerceIn(0, height - 1)
    private val bottomRow = (height * PLAY_BOTTOM).toInt().coerceIn(topRow + 1, height)
    private val gw = max(1, width / step)
    private val gh = max(1, (bottomRow - topRow) / step)

    // Static top UI exclusion zones (X button top-left, HI badge top-right)
    private val uiBandMaxY = (height * 0.088f).toInt()
    private val leftUiMaxX = (width * 0.14f).toInt()
    private val rightUiMinX = (width * 0.72f).toInt()

    // Dynamic exclusion rectangle for our own floating overlay pill (in capture coordinates)
    @Volatile private var ovX0 = -1
    @Volatile private var ovY0 = -1
    @Volatile private var ovX1 = -1
    @Volatile private var ovY1 = -1

    private val mask = ByteArray(gw * gh)
    private val visited = ByteArray(gw * gh)
    private val stack = IntArray(gw * gh)

    private val sampleCount = 11
    private val sampleXs = IntArray(sampleCount) { i ->
        ((width * (i + 1)) / (sampleCount + 1)).coerceIn(0, width - 1)
    }
    private val medR = IntArray(sampleCount)
    private val medG = IntArray(sampleCount)
    private val medB = IntArray(sampleCount)

    private val history = ArrayList<Sample>(10)
    var lastVx: Float = 0f
        private set
    var lastVy: Float = 0f
        private set
    var lastBallArea: Int = 0
        private set
    var lastPaddleWidth: Int = 0
        private set
    var lastBgR: Int = 0
        private set
    var lastBgG: Int = 0
        private set
    var lastBgB: Int = 0
        private set

    fun setOverlayExclusion(x0: Int, y0: Int, x1: Int, y1: Int) {
        ovX0 = x0
        ovY0 = y0
        ovX1 = x1
        ovY1 = y1
    }

    fun reset() {
        history.clear()
        lastVx = 0f
        lastVy = 0f
    }

    private fun isExcluded(x: Int, y: Int): Boolean {
        if (y < uiBandMaxY && (x < leftUiMaxX || x > rightUiMinX)) return true
        val ox0 = ovX0
        if (ox0 >= 0 && x in ox0..ovX1 && y in ovY0..ovY1) return true
        return false
    }

    private fun medianN(arr: IntArray, n: Int): Int {
        for (i in 1 until n) {
            val v = arr[i]
            var j = i - 1
            while (j >= 0 && arr[j] > v) {
                arr[j + 1] = arr[j]
                j--
            }
            arr[j + 1] = v
        }
        return arr[n / 2]
    }

    private fun isForeground(r: Int, g: Int, b: Int, bgR: Int, bgG: Int, bgB: Int): Boolean {
        val dr = abs(r - bgR)
        val dg = abs(g - bgG)
        val db = abs(b - bgB)
        if (max(dr, max(dg, db)) <= DIFF_THRESH) return false

        val r1 = (r + 1f) / (bgR + 1f)
        val g1 = (g + 1f) / (bgG + 1f)
        val b1 = (b + 1f) / (bgB + 1f)
        val mn1 = min(r1, min(g1, b1))
        val mx1 = max(r1, max(g1, b1))
        if ((mx1 - mn1) < 0.12f && mn1 > 0.60f && mx1 < 1.05f) return false

        val r2 = (256f - r) / (256f - bgR)
        val g2 = (256f - g) / (256f - bgG)
        val b2 = (256f - b) / (256f - bgB)
        val mn2 = min(r2, min(g2, b2))
        val mx2 = max(r2, max(g2, b2))
        if ((mx2 - mn2) < 0.12f && mn2 > 0.60f && mx2 < 1.05f) return false

        return true
    }

    fun findBall(pixels: ByteArray, rowStride: Int, pixelStride: Int): Point? {
        mask.fill(0)
        visited.fill(0)
        val midGy = gh / 2

        for (gy in 0 until gh) {
            val y = topRow + gy * step
            val rowOff = y * rowStride

            // Sample background only from non-excluded pixels in this row
            var sc = 0
            for (i in 0 until sampleCount) {
                val sx = sampleXs[i]
                if (!isExcluded(sx, y)) {
                    val pOff = rowOff + sx * pixelStride
                    medR[sc] = pixels[pOff].toInt() and 0xFF
                    medG[sc] = pixels[pOff + 1].toInt() and 0xFF
                    medB[sc] = pixels[pOff + 2].toInt() and 0xFF
                    sc++
                }
            }
            if (sc == 0) {
                for (i in 0 until sampleCount) {
                    val pOff = rowOff + sampleXs[i] * pixelStride
                    medR[i] = pixels[pOff].toInt() and 0xFF
                    medG[i] = pixels[pOff + 1].toInt() and 0xFF
                    medB[i] = pixels[pOff + 2].toInt() and 0xFF
                }
                sc = sampleCount
            }
            val bgR = medianN(medR, sc)
            val bgG = medianN(medG, sc)
            val bgB = medianN(medB, sc)

            if (gy == midGy) {
                lastBgR = bgR
                lastBgG = bgG
                lastBgB = bgB
            }

            val mRow = gy * gw
            for (gx in 0 until gw) {
                val x = gx * step
                if (isExcluded(x, y)) continue
                val pOff = rowOff + x * pixelStride
                val r = pixels[pOff].toInt() and 0xFF
                val g = pixels[pOff + 1].toInt() and 0xFF
                val b = pixels[pOff + 2].toInt() and 0xFF
                if (isForeground(r, g, b, bgR, bgG, bgB)) {
                    mask[mRow + gx] = 1
                }
            }
        }

        // Real ball is ~80-87 grid px (40-87 when partially near an edge); Game Over popups are >200
        var bestArea = MIN_BALL_AREA - 1
        val maxDim = (gw * 0.17f).toInt()
        var bestX = -1f
        var bestY = -1f
        var foundArea = 0

        for (gy in 0 until gh) {
            val mRow = gy * gw
            for (gx in 0 until gw) {
                val idx = mRow + gx
                if (mask[idx].toInt() == 1 && visited[idx].toInt() == 0) {
                    var sp = 0
                    stack[sp++] = idx
                    visited[idx] = 1
                    var minX = gx; var maxX = gx
                    var minY = gy; var maxY = gy
                    var sumX = 0L; var sumY = 0L
                    var area = 0

                    while (sp > 0) {
                        val cur = stack[--sp]
                        val cx = cur % gw
                        val cy = cur / gw
                        area++
                        sumX += cx
                        sumY += cy
                        if (cx < minX) minX = cx
                        if (cx > maxX) maxX = cx
                        if (cy < minY) minY = cy
                        if (cy > maxY) maxY = cy

                        if (cx + 1 < gw) {
                            val n = cur + 1
                            if (mask[n].toInt() == 1 && visited[n].toInt() == 0) {
                                visited[n] = 1; stack[sp++] = n
                            }
                        }
                        if (cx - 1 >= 0) {
                            val n = cur - 1
                            if (mask[n].toInt() == 1 && visited[n].toInt() == 0) {
                                visited[n] = 1; stack[sp++] = n
                            }
                        }
                        if (cy + 1 < gh) {
                            val n = cur + gw
                            if (mask[n].toInt() == 1 && visited[n].toInt() == 0) {
                                visited[n] = 1; stack[sp++] = n
                            }
                        }
                        if (cy - 1 >= 0) {
                            val n = cur - gw
                            if (mask[n].toInt() == 1 && visited[n].toInt() == 0) {
                                visited[n] = 1; stack[sp++] = n
                            }
                        }
                    }

                    val bw = maxX - minX + 1
                    val bh = maxY - minY + 1
                    val aspect = bw.toFloat() / max(bh, 1).toFloat()
                    if (area in (bestArea + 1)..MAX_BALL_AREA &&
                        bw >= 3 && bh >= 3 && bw < maxDim && bh < maxDim &&
                        aspect in 0.45f..2.2f
                    ) {
                        bestArea = area
                        foundArea = area
                        bestX = (sumX.toFloat() / area) * step
                        bestY = topRow + (sumY.toFloat() / area) * step
                    }
                }
            }
        }

        lastBallArea = foundArea
        return if (bestX >= 0f) Point(bestX, bestY) else null
    }

    fun findPaddleFast(pixels: ByteArray, rowStride: Int, pixelStride: Int, paddleYNorm: Float): Float? {
        val y = (height * paddleYNorm).toInt().coerceIn(0, height - 1)
        val rowOff = y * rowStride
        for (i in 0 until sampleCount) {
            val pOff = rowOff + sampleXs[i] * pixelStride
            medR[i] = pixels[pOff].toInt() and 0xFF
            medG[i] = pixels[pOff + 1].toInt() and 0xFF
            medB[i] = pixels[pOff + 2].toInt() and 0xFF
        }
        val bgR = medianN(medR, sampleCount)
        val bgG = medianN(medG, sampleCount)
        val bgB = medianN(medB, sampleCount)

        var count = 0
        var sumX = 0L
        for (x in 0 until width) {
            val pOff = rowOff + x * pixelStride
            val r = pixels[pOff].toInt() and 0xFF
            val g = pixels[pOff + 1].toInt() and 0xFF
            val b = pixels[pOff + 2].toInt() and 0xFF
            if (isForeground(r, g, b, bgR, bgG, bgB)) {
                count++
                sumX += x
            }
        }
        val minW = (width * 0.14f).toInt()
        val maxW = (width * 0.45f).toInt()
        return if (count in minW..maxW) {
            lastPaddleWidth = count
            sumX.toFloat() / count
        } else {
            lastPaddleWidth = 0
            null
        }
    }

    fun findPaddle(pixels: ByteArray, rowStride: Int, pixelStride: Int): Point? {
        val yStart = (height * 0.89f).toInt().coerceIn(0, height - 1)
        val yEnd = (height * 0.96f).toInt().coerceIn(yStart + 1, height)
        var bestCount = 0
        var bestX = -1f
        var bestY = -1f

        val minWidthPx = (width * 0.14f).toInt()
        val maxWidthPx = (width * 0.45f).toInt()

        var y = yStart
        while (y < yEnd) {
            val rowOff = y * rowStride
            for (i in 0 until sampleCount) {
                val pOff = rowOff + sampleXs[i] * pixelStride
                medR[i] = pixels[pOff].toInt() and 0xFF
                medG[i] = pixels[pOff + 1].toInt() and 0xFF
                medB[i] = pixels[pOff + 2].toInt() and 0xFF
            }
            val bgR = medianN(medR, sampleCount)
            val bgG = medianN(medG, sampleCount)
            val bgB = medianN(medB, sampleCount)

            var count = 0
            var sumX = 0L
            for (x in 0 until width) {
                val pOff = rowOff + x * pixelStride
                val r = pixels[pOff].toInt() and 0xFF
                val g = pixels[pOff + 1].toInt() and 0xFF
                val b = pixels[pOff + 2].toInt() and 0xFF
                if (isForeground(r, g, b, bgR, bgG, bgB)) {
                    count++
                    sumX += x
                }
            }
            if (count in minWidthPx..maxWidthPx && count > bestCount) {
                bestCount = count
                bestX = sumX.toFloat() / count
                bestY = y.toFloat()
            }
            y += 2
        }

        lastPaddleWidth = bestCount
        return if (bestX >= 0f) Point(bestX, bestY) else null
    }

    fun addSample(nowSec: Double, ball: Point) {
        if (history.isNotEmpty()) {
            val last = history[history.size - 1]
            if (abs(ball.x - last.x) + abs(ball.y - last.y) < 0.5f) return
        }
        if (history.size >= 2) {
            val p1 = history[history.size - 2]
            val p2 = history[history.size - 1]
            val wallBounce = (p2.x - p1.x) * (ball.x - p2.x) < 0f
            val verticalBounce = (p2.y - p1.y) * (ball.y - p2.y) < 0f
            if (wallBounce || verticalBounce) {
                if (wallBounce) lastVx = -lastVx
                if (verticalBounce) lastVy = -lastVy
                history.clear()
            }
        }
        history.add(Sample(nowSec, ball.x, ball.y))
        if (history.size > 8) {
            history.removeAt(0)
        }
        updateVelocity()
    }

    private fun updateVelocity() {
        val n = history.size
        if (n >= 3) {
            val startIdx = if (n >= 4) 1 else 0
            val count = n - startIdx
            val t0 = history[startIdx].t
            var sumT = 0.0
            var sumX = 0.0
            var sumY = 0.0
            for (i in startIdx until n) {
                val s = history[i]
                sumT += (s.t - t0)
                sumX += s.x
                sumY += s.y
            }
            val meanT = sumT / count
            val meanX = sumX / count
            val meanY = sumY / count
            var denom = 0.0
            var numX = 0.0
            var numY = 0.0
            for (i in startIdx until n) {
                val s = history[i]
                val dt = (s.t - t0) - meanT
                denom += dt * dt
                numX += dt * (s.x - meanX)
                numY += dt * (s.y - meanY)
            }
            if (denom > 1e-7) {
                lastVx = (numX / denom).toFloat()
                lastVy = (numY / denom).toFloat()
            }
        } else if (n == 2) {
            val s0 = history[0]
            val s1 = history[1]
            val dt = (s1.t - s0.t).toFloat().coerceAtLeast(0.001f)
            val mvx = (s1.x - s0.x) / dt
            val mvy = (s1.y - s0.y) / dt
            if (abs(lastVy) > 30f && (mvy * lastVy > 0f)) {
                lastVx = 0.55f * mvx + 0.45f * lastVx
                lastVy = 0.55f * mvy + 0.45f * lastVy
            } else {
                lastVx = mvx
                lastVy = mvy
            }
        }
    }

    private fun reflect(x: Float, lo: Float, hi: Float): Float {
        val span = hi - lo
        if (span <= 1f) return lo
        var d = (x - lo) % (2f * span)
        if (d < 0f) d += 2f * span
        return lo + if (d <= span) d else 2f * span - d
    }

    fun predictTargetX(paddleYNorm: Float = PADDLE_Y_DEFAULT): Float {
        val newest = history.lastOrNull() ?: return width * 0.5f
        val vx = lastVx
        val vy = lastVy

        val leftWall = width * LEFT_WALL_X
        val rightWall = width * RIGHT_WALL_X
        val hitY = height * (paddleYNorm - 0.038f).coerceIn(0.855f, 0.892f)
        val topY = height * TOP_BOUNCE_Y

        val predicted = when {
            vy > 15f -> {
                val timeToHit = ((hitY - newest.y) / vy).coerceIn(0f, 3f)
                reflect(newest.x + vx * timeToHit, leftWall, rightWall)
            }
            vy < -15f -> {
                val totalY = max(0f, newest.y - topY) + max(0f, hitY - topY)
                val timeToHit = (totalY / (-vy)).coerceIn(0f, 4f)
                val raw = reflect(newest.x + vx * timeToHit, leftWall, rightWall)
                if (newest.y > height * 0.50f) {
                    (raw + width * 0.5f) * 0.5f
                } else {
                    raw
                }
            }
            else -> newest.x
        }

        return predicted.coerceIn(width * 0.12f, width * 0.88f)
    }
}
