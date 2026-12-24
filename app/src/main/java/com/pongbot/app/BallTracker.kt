package com.pongbot.app

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class BallTracker(
    private val width: Int,
    private val height: Int
) {
    companion object {
        const val PLAY_TOP = 0.095f
        const val PLAY_BOTTOM = 0.895f
        const val PADDLE_Y_DEFAULT = 0.925f
        const val HIT_Y = 0.885f
        const val DIFF_THRESH = 45
    }

    data class Point(val x: Float, val y: Float)
    private data class Sample(val t: Double, val x: Float, val y: Float)

    private val step = 2
    private val topRow = (height * PLAY_TOP).toInt().coerceIn(0, height - 1)
    private val bottomRow = (height * PLAY_BOTTOM).toInt().coerceIn(topRow + 1, height)
    private val gw = max(1, width / step)
    private val gh = max(1, (bottomRow - topRow) / step)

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

    private val history = ArrayList<Sample>(12)

    fun reset() {
        history.clear()
    }

    private fun median11(arr: IntArray): Int {
        // Simple insertion sort on 11 ints (allocation-free, ultra fast)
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

        // Ignore the big translucent score digit in the center (uniformly darkened/lightened bg)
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

        for (gy in 0 until gh) {
            val y = topRow + gy * step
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

            val mRow = gy * gw
            for (gx in 0 until gw) {
                val pOff = rowOff + (gx * step) * pixelStride
                val r = pixels[pOff].toInt() and 0xFF
                val g = pixels[pOff + 1].toInt() and 0xFF
                val b = pixels[pOff + 2].toInt() and 0xFF
                if (isForeground(r, g, b, bgR, bgG, bgB)) {
                    mask[mRow + gx] = 1
                }
            }
        }

        var bestArea = max(4, (gw * gw * 0.0005f).toInt())
        val maxDim = (gw * 0.18f).toInt()
        var bestX = -1f
        var bestY = -1f

        for (gy in 0 until gh) {
            val mRow = gy * gw
            for (gx in 0 until gw) {
                val idx = mRow + gx
                if (mask[idx].toInt() == 1 && visited[idx].toInt() == 0) {
                    var sp = 0
                    stack[sp++] = idx
                    visited[idx] = 1
                    var minX = gx
                    var maxX = gx
                    var minY = gy
                    var maxY = gy
                    var sumX = 0L
                    var sumY = 0L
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
                    if (area > bestArea && bw < maxDim && bh < maxDim) {
                        bestArea = area
                        bestX = (sumX.toFloat() / area) * step
                        bestY = topRow + (sumY.toFloat() / area) * step
                    }
                }
            }
        }

        return if (bestX >= 0f) Point(bestX, bestY) else null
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
            if (abs(ball.x - last.x) + abs(ball.y - last.y) < 0.5f) return
        }
        if (history.size >= 2) {
            val p1 = history[history.size - 2]
            val p2 = history[history.size - 1]
            val wallBounce = (p2.x - p1.x) * (ball.x - p2.x) < 0f
            val verticalBounce = (p2.y - p1.y) * (ball.y - p2.y) < 0f
            if (wallBounce || verticalBounce) {
                val keep = history[history.size - 1]
                history.clear()
                history.add(keep)
            }
        }
        history.add(Sample(nowSec, ball.x, ball.y))
        if (history.size > 8) {
            history.removeAt(0)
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
        if (history.isEmpty()) return width * 0.5f
        val newest = history[history.size - 1]
        if (history.size < 2) return clampTarget(newest.x)

        val oldest = history[0]
        val dt = (newest.t - oldest.t).toFloat().coerceAtLeast(0.001f)
        val vx = (newest.x - oldest.x) / dt
        val vy = (newest.y - oldest.y) / dt

        val radius = width * 0.04f
        val hitY = height * (paddleYNorm - 0.035f).coerceIn(0.84f, 0.90f)
        val topY = height * PLAY_TOP + radius

        val predicted = when {
            vy > 15f -> {
                // Ball heading DOWN: solve exact x where it crosses the paddle line
                val timeToHit = ((hitY - newest.y) / vy).coerceIn(0f, 3f)
                reflect(newest.x + vx * timeToHit, radius, width - radius)
            }
            vy < -15f -> {
                // Ball heading UP: predict bounce off top wall back to paddle line
                val totalY = max(0f, newest.y - topY) + max(0f, hitY - topY)
                val timeToHit = (totalY / (-vy)).coerceIn(0f, 4f)
                val raw = reflect(newest.x + vx * timeToHit, radius, width - radius)
                // While still in lower half heading up, blend lightly toward center to prevent jitter
                if (newest.y > height * 0.50f) {
                    (raw + width * 0.5f) * 0.5f
                } else {
                    raw
                }
            }
            else -> newest.x
        }

        return clampTarget(predicted)
    }

    private fun clampTarget(x: Float): Float {
        return x.coerceIn(width * 0.12f, width * 0.88f)
    }
}
