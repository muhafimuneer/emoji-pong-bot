package com.pongbot.app

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

class BallTracker(
    private val width: Int,
    private val height: Int
) {
    companion object {
        // Scan slightly higher than bounce ceiling so the top of the emoji is never clipped
        const val PLAY_TOP = 0.068f
        const val PLAY_BOTTOM = 0.895f
        const val TOP_BOUNCE_Y = 0.098f
        const val LEFT_WALL_X = 0.038f
        const val RIGHT_WALL_X = 0.962f
        const val PADDLE_Y_DEFAULT = 0.922f
        const val HIT_Y_DEFAULT = 0.884f
        const val DIFF_THRESH = 42
    }

    data class Point(val x: Float, val y: Float)
    private data class Sample(val t: Double, val x: Float, val y: Float)

    private val topRow = (height * PLAY_TOP).toInt().coerceIn(0, height - 1)
    private val bottomRow = (height * PLAY_BOTTOM).toInt().coerceIn(topRow + 1, height)

    // Coarse full-frame buffers (step = 2)
    private val fullStep = 2
    private val fullGw = max(1, width / fullStep)
    private val fullGh = max(1, (bottomRow - topRow) / fullStep)
    private val fullMask = ByteArray(fullGw * fullGh)
    private val fullVisited = ByteArray(fullGw * fullGh)
    private val fullStack = IntArray(fullGw * fullGh)

    // Full-resolution ROI buffers (step = 1, max 120x120 box)
    private val roiMaxDim = 128
    private val roiMask = ByteArray(roiMaxDim * roiMaxDim)
    private val roiVisited = ByteArray(roiMaxDim * roiMaxDim)
    private val roiStack = IntArray(roiMaxDim * roiMaxDim)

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
    private var lastBall: Point? = null
    private var lastBallTime: Double = 0.0

    fun reset() {
        history.clear()
        lastVx = 0f
        lastVy = 0f
        lastBall = null
        lastBallTime = 0.0
    }

    private fun median11(arr: IntArray): Int {
        for (i in 1 until sampleCount) {
            val v = arr[i]
            var j = i - 1
            while (j >= 0 && arr[j] > v) {
                arr[j + 1] = arr[j]
                j--
            }
            arr[j + 1] = v
        }
        return arr[sampleCount / 2]
    }

    private fun isForeground(r: Int, g: Int, b: Int, bgR: Int, bgG: Int, bgB: Int): Boolean {
        val dr = abs(r - bgR)
        val dg = abs(g - bgG)
        val db = abs(b - bgB)
        if (max(dr, max(dg, db)) <= DIFF_THRESH) return false

        // Ignore the big translucent score digits (uniformly darkened or lightened bg)
        val r1 = (r + 1f) / (bgR + 1f)
        val g1 = (g + 1f) / (bgG + 1f)
        val b1 = (b + 1f) / (bgB + 1f)
        val mn1 = min(r1, min(g1, b1))
        val mx1 = max(r1, max(g1, b1))
        if ((mx1 - mn1) < 0.16f && mn1 > 0.50f && mx1 < 1.10f) return false

        val r2 = (256f - r) / (256f - bgR)
        val g2 = (256f - g) / (256f - bgG)
        val b2 = (256f - b) / (256f - bgB)
        val mn2 = min(r2, min(g2, b2))
        val mx2 = max(r2, max(g2, b2))
        if ((mx2 - mn2) < 0.16f && mn2 > 0.50f && mx2 < 1.10f) return false

        return true
    }

    /**
     * Fast full-resolution (step=1) ROI search around the predicted ball location,
     * with automatic fallback to full-frame scan if not found.
     */
    fun findBall(pixels: ByteArray, rowStride: Int, pixelStride: Int, nowSec: Double): Point? {
        val prev = lastBall
        if (prev != null && (nowSec - lastBallTime) < 0.18) {
            val dt = (nowSec - lastBallTime).toFloat().coerceIn(0f, 0.08f)
            val predX = (prev.x + lastVx * dt).coerceIn(0f, (width - 1).toFloat())
            val predY = (prev.y + lastVy * dt).coerceIn(topRow.toFloat(), (bottomRow - 1).toFloat())
            val roiHit = findBallInRoi(pixels, rowStride, pixelStride, predX, predY)
            if (roiHit != null) {
                lastBall = roiHit
                lastBallTime = nowSec
                return roiHit
            }
        }

        val fullHit = findBallFullFrame(pixels, rowStride, pixelStride, prev)
        if (fullHit != null) {
            lastBall = fullHit
            lastBallTime = nowSec
        }
        return fullHit
    }

    private fun findBallInRoi(
        pixels: ByteArray,
        rowStride: Int,
        pixelStride: Int,
        centerX: Float,
        centerY: Float
    ): Point? {
        val halfBox = 52
        val x0 = (centerX.toInt() - halfBox).coerceIn(0, width - 1)
        val x1 = (centerX.toInt() + halfBox).coerceIn(x0 + 1, width)
        val y0 = (centerY.toInt() - halfBox).coerceIn(topRow, bottomRow - 1)
        val y1 = (centerY.toInt() + halfBox).coerceIn(y0 + 1, bottomRow)

        val rw = min(roiMaxDim, x1 - x0)
        val rh = min(roiMaxDim, y1 - y0)
        if (rw < 8 || rh < 8) return null

        val total = rw * rh
        for (i in 0 until total) {
            roiMask[i] = 0
            roiVisited[i] = 0
        }

        for (ry in 0 until rh) {
            val y = y0 + ry
            val rowOff = y * rowStride
            for (i in 0 until sampleCount) {
                val pOff = rowOff + sampleXs[i] * pixelStride
                medR[i] = pixels[pOff].toInt() and 0xFF
                medG[i] = pixels[pOff + 1].toInt() and 0xFF
                medB[i] = pixels[pOff + 2].toInt() and 0xFF
            }
            val bgR = median11(medR)
            val bgG = median11(medG)
            val bgB = median11(medB)

            val mRow = ry * rw
            for (rx in 0 until rw) {
                val pOff = rowOff + (x0 + rx) * pixelStride
                val r = pixels[pOff].toInt() and 0xFF
                val g = pixels[pOff + 1].toInt() and 0xFF
                val b = pixels[pOff + 2].toInt() and 0xFF
                if (isForeground(r, g, b, bgR, bgG, bgB)) {
                    roiMask[mRow + rx] = 1
                }
            }
        }

        val minArea = max(18, (width * width * 0.0005f).toInt())
        val maxDim = (width * 0.19f).toInt()
        var bestScore = Float.MAX_VALUE
        var bestX = -1f
        var bestY = -1f

        for (ry in 0 until rh) {
            val mRow = ry * rw
            for (rx in 0 until rw) {
                val idx = mRow + rx
                if (roiMask[idx].toInt() == 1 && roiVisited[idx].toInt() == 0) {
                    var sp = 0
                    roiStack[sp++] = idx
                    roiVisited[idx] = 1
                    var minX = rx; var maxX = rx
                    var minY = ry; var maxY = ry
                    var sumX = 0L; var sumY = 0L
                    var area = 0

                    while (sp > 0) {
                        val cur = roiStack[--sp]
                        val cx = cur % rw
                        val cy = cur / rw
                        area++
                        sumX += cx
                        sumY += cy
                        if (cx < minX) minX = cx
                        if (cx > maxX) maxX = cx
                        if (cy < minY) minY = cy
                        if (cy > maxY) maxY = cy

                        if (cx + 1 < rw) {
                            val n = cur + 1
                            if (roiMask[n].toInt() == 1 && roiVisited[n].toInt() == 0) {
                                roiVisited[n] = 1; roiStack[sp++] = n
                            }
                        }
                        if (cx - 1 >= 0) {
                            val n = cur - 1
                            if (roiMask[n].toInt() == 1 && roiVisited[n].toInt() == 0) {
                                roiVisited[n] = 1; roiStack[sp++] = n
                            }
                        }
                        if (cy + 1 < rh) {
                            val n = cur + rw
                            if (roiMask[n].toInt() == 1 && roiVisited[n].toInt() == 0) {
                                roiVisited[n] = 1; roiStack[sp++] = n
                            }
                        }
                        if (cy - 1 >= 0) {
                            val n = cur - rw
                            if (roiMask[n].toInt() == 1 && roiVisited[n].toInt() == 0) {
                                roiVisited[n] = 1; roiStack[sp++] = n
                            }
                        }
                    }

                    val bw = maxX - minX + 1
                    val bh = maxY - minY + 1
                    if (area >= minArea && bw < maxDim && bh < maxDim) {
                        val bx = x0 + sumX.toFloat() / area
                        val by = y0 + sumY.toFloat() / area
                        val dist = hypot(bx - centerX, by - centerY)
                        // Prefer closest compact blob to predicted center
                        val score = dist - min(area, 400) * 0.02f
                        if (score < bestScore) {
                            bestScore = score
                            bestX = bx
                            bestY = by
                        }
                    }
                }
            }
        }

        return if (bestX >= 0f) Point(bestX, bestY) else null
    }

    private fun findBallFullFrame(
        pixels: ByteArray,
        rowStride: Int,
        pixelStride: Int,
        hint: Point?
    ): Point? {
        fullMask.fill(0)
        fullVisited.fill(0)

        for (gy in 0 until fullGh) {
            val y = topRow + gy * fullStep
            val rowOff = y * rowStride

            for (i in 0 until sampleCount) {
                val pOff = rowOff + sampleXs[i] * pixelStride
                medR[i] = pixels[pOff].toInt() and 0xFF
                medG[i] = pixels[pOff + 1].toInt() and 0xFF
                medB[i] = pixels[pOff + 2].toInt() and 0xFF
            }
            val bgR = median11(medR)
            val bgG = median11(medG)
            val bgB = median11(medB)

            val mRow = gy * fullGw
            for (gx in 0 until fullGw) {
                val pOff = rowOff + (gx * fullStep) * pixelStride
                val r = pixels[pOff].toInt() and 0xFF
                val g = pixels[pOff + 1].toInt() and 0xFF
                val b = pixels[pOff + 2].toInt() and 0xFF
                if (isForeground(r, g, b, bgR, bgG, bgB)) {
                    fullMask[mRow + gx] = 1
                }
            }
        }

        val minArea = max(5, (fullGw * fullGw * 0.0005f).toInt())
        val maxDim = (fullGw * 0.19f).toInt()
        var bestArea = minArea
        var bestDist = Float.MAX_VALUE
        var bestX = -1f
        var bestY = -1f

        for (gy in 0 until fullGh) {
            val mRow = gy * fullGw
            for (gx in 0 until fullGw) {
                val idx = mRow + gx
                if (fullMask[idx].toInt() == 1 && fullVisited[idx].toInt() == 0) {
                    var sp = 0
                    fullStack[sp++] = idx
                    fullVisited[idx] = 1
                    var minX = gx; var maxX = gx
                    var minY = gy; var maxY = gy
                    var sumX = 0L; var sumY = 0L
                    var area = 0

                    while (sp > 0) {
                        val cur = fullStack[--sp]
                        val cx = cur % fullGw
                        val cy = cur / fullGw
                        area++
                        sumX += cx
                        sumY += cy
                        if (cx < minX) minX = cx
                        if (cx > maxX) maxX = cx
                        if (cy < minY) minY = cy
                        if (cy > maxY) maxY = cy

                        if (cx + 1 < fullGw) {
                            val n = cur + 1
                            if (fullMask[n].toInt() == 1 && fullVisited[n].toInt() == 0) {
                                fullVisited[n] = 1; fullStack[sp++] = n
                            }
                        }
                        if (cx - 1 >= 0) {
                            val n = cur - 1
                            if (fullMask[n].toInt() == 1 && fullVisited[n].toInt() == 0) {
                                fullVisited[n] = 1; fullStack[sp++] = n
                            }
                        }
                        if (cy + 1 < fullGh) {
                            val n = cur + fullGw
                            if (fullMask[n].toInt() == 1 && fullVisited[n].toInt() == 0) {
                                fullVisited[n] = 1; fullStack[sp++] = n
                            }
                        }
                        if (cy - 1 >= 0) {
                            val n = cur - fullGw
                            if (fullMask[n].toInt() == 1 && fullVisited[n].toInt() == 0) {
                                fullVisited[n] = 1; fullStack[sp++] = n
                            }
                        }
                    }

                    val bw = maxX - minX + 1
                    val bh = maxY - minY + 1
                    if (area >= minArea && bw < maxDim && bh < maxDim) {
                        val bx = (sumX.toFloat() / area) * fullStep
                        val by = topRow + (sumY.toFloat() / area) * fullStep
                        if (hint != null) {
                            val d = hypot(bx - hint.x, by - hint.y)
                            if (d < bestDist) {
                                bestDist = d
                                bestX = bx
                                bestY = by
                            }
                        } else if (area > bestArea) {
                            bestArea = area
                            bestX = bx
                            bestY = by
                        }
                    }
                }
            }
        }

        return if (bestX >= 0f) Point(bestX, bestY) else null
    }

    /** Ultra-fast single-row paddle X lookup (<0.05ms) for closed-loop drift checks. */
    fun findPaddleFast(pixels: ByteArray, rowStride: Int, pixelStride: Int, paddleYNorm: Float): Float? {
        val y = (height * paddleYNorm).toInt().coerceIn(0, height - 1)
        val rowOff = y * rowStride
        for (i in 0 until sampleCount) {
            val pOff = rowOff + sampleXs[i] * pixelStride
            medR[i] = pixels[pOff].toInt() and 0xFF
            medG[i] = pixels[pOff + 1].toInt() and 0xFF
            medB[i] = pixels[pOff + 2].toInt() and 0xFF
        }
        val bgR = median11(medR)
        val bgG = median11(medG)
        val bgB = median11(medB)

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
        val minW = (width * 0.12f).toInt()
        val maxW = (width * 0.48f).toInt()
        return if (count in minW..maxW) sumX.toFloat() / count else null
    }

    fun findPaddle(pixels: ByteArray, rowStride: Int, pixelStride: Int): Point? {
        val yStart = (height * 0.89f).toInt().coerceIn(0, height - 1)
        val yEnd = (height * 0.96f).toInt().coerceIn(yStart + 1, height)
        var bestCount = 0
        var bestX = -1f
        var bestY = -1f

        val minWidthPx = (width * 0.12f).toInt()
        val maxWidthPx = (width * 0.48f).toInt()

        var y = yStart
        while (y < yEnd) {
            val rowOff = y * rowStride
            for (i in 0 until sampleCount) {
                val pOff = rowOff + sampleXs[i] * pixelStride
                medR[i] = pixels[pOff].toInt() and 0xFF
                medG[i] = pixels[pOff + 1].toInt() and 0xFF
                medB[i] = pixels[pOff + 2].toInt() and 0xFF
            }
            val bgR = median11(medR)
            val bgG = median11(medG)
            val bgB = median11(medB)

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

        return if (bestX >= 0f) Point(bestX, bestY) else null
    }

    fun addSample(nowSec: Double, ball: Point) {
        if (history.isNotEmpty()) {
            val last = history[history.size - 1]
            if (abs(ball.x - last.x) + abs(ball.y - last.y) < 0.35f) return
        }
        if (history.size >= 2) {
            val p1 = history[history.size - 2]
            val p2 = history[history.size - 1]
            val wallBounce = (p2.x - p1.x) * (ball.x - p2.x) < 0f
            val verticalBounce = (p2.y - p1.y) * (ball.y - p2.y) < 0f
            if (wallBounce || verticalBounce) {
                // Drop contaminated bounce turnaround point; reflect cached velocity for 1 frame
                if (wallBounce) lastVx = -lastVx
                if (verticalBounce) lastVy = -lastVy
                history.clear()
            }
        }
        history.add(Sample(nowSec, ball.x, ball.y))
        if (history.size > 7) {
            history.removeAt(0)
        }
        updateVelocity()
    }

    private fun updateVelocity() {
        val n = history.size
        if (n >= 3) {
            // Skip history[0] when we have >=4 samples since it is closest to a bounce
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
            // Blend 2-point velocity with reflected cached velocity to damp bounce-frame jitter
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
                // Ball heading DOWN: solve exact intercept at paddle hit line
                val timeToHit = ((hitY - newest.y) / vy).coerceIn(0f, 3f)
                reflect(newest.x + vx * timeToHit, leftWall, rightWall)
            }
            vy < -15f -> {
                // Ball heading UP: pre-position smoothly toward predicted next landing spot
                val totalY = max(0f, newest.y - topY) + max(0f, hitY - topY)
                val timeToHit = (totalY / (-vy)).coerceIn(0f, 4f)
                val raw = reflect(newest.x + vx * timeToHit, leftWall, rightWall)
                // Smoothly blend from center (just after paddle hit) to full prediction near top
                val progress = ((height * 0.78f - newest.y) / (height * 0.48f)).coerceIn(0.25f, 1f)
                width * 0.5f * (1f - progress) + raw * progress
            }
            else -> newest.x
        }

        return predicted.coerceIn(width * 0.115f, width * 0.885f)
    }
}
