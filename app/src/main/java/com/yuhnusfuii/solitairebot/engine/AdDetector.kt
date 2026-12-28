package com.yuhnusfuii.solitairebot.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import kotlin.math.abs

/**
 * Safely locates small close / skip button icons strictly in the top-right or top-left
 * corners of an interstitial ad screen. Never returns coordinates inside the ad body.
 */
object AdDetector {

    /**
     * Checks top-right then top-left corners for a compact, high-contrast circular/square
     * close button (e.g. white X on dark circle, or dark X on light circle).
     * Returns the tap center if found with strong confidence, or null otherwise.
     *
     * @param ignore area covered by the bot's own panel, whose buttons look just like close buttons
     */
    fun findCloseButton(bitmap: Bitmap, ignore: Rect? = null): PointF? {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 200 || h < 300) return null

        // Only search safe outer top corners (skip very top status bar edge)
        val topY = (h * 0.03f).toInt()
        val bottomY = (h * 0.115f).toInt()
        val rightZone = intArrayOf((w * 0.85f).toInt(), (w * 0.975f).toInt())
        val leftZone = intArrayOf((w * 0.025f).toInt(), (w * 0.15f).toInt())

        // Prefer top-right first (most common ad close button position)
        findCrossInCorner(bitmap, rightZone[0], topY, rightZone[1], bottomY, ignore)?.let { return it }
        findCrossInCorner(bitmap, leftZone[0], topY, leftZone[1], bottomY, ignore)?.let { return it }
        return null
    }

    /**
     * Detects a small X-like glyph by measuring local luminance contrast and diagonal symmetry
     * inside a sliding window in the corner region.
     */
    private fun findCrossInCorner(
        bitmap: Bitmap,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        ignore: Rect?
    ): PointF? {
        val r = 18 // half-size of close button candidate (~36px icon)
        if (x1 - x0 < r * 2 + 4 || y1 - y0 < r * 2 + 4) return null

        var bestScore = 0f
        var bestX = -1
        var bestY = -1

        var cy = y0 + r
        while (cy <= y1 - r) {
            var cx = x0 + r
            while (cx <= x1 - r) {
                if (ignore != null && ignore.contains(cx, cy)) {
                    cx += 8
                    continue
                }
                val centerLum = luminance(bitmap.getPixel(cx, cy))
                // Sample ring around center to get local button background luminance
                val ring = intArrayOf(
                    luminance(bitmap.getPixel(cx - r, cy)),
                    luminance(bitmap.getPixel(cx + r, cy)),
                    luminance(bitmap.getPixel(cx, cy - r)),
                    luminance(bitmap.getPixel(cx, cy + r))
                )
                val ringAvg = ring.average().toFloat()
                val ringSpread = ring.max() - ring.min()

                // Close button usually sits on a fairly uniform circle/badge
                if (ringSpread <= 55) {
                    val centerContrast = abs(centerLum - ringAvg)
                    if (centerContrast > 60f) {
                        // Verify diagonal arms match center contrast (characteristic of an 'X')
                        val d = r / 2
                        val diagDiffs = listOf(
                            abs(luminance(bitmap.getPixel(cx - d, cy - d)) - ringAvg),
                            abs(luminance(bitmap.getPixel(cx + d, cy - d)) - ringAvg),
                            abs(luminance(bitmap.getPixel(cx - d, cy + d)) - ringAvg),
                            abs(luminance(bitmap.getPixel(cx + d, cy + d)) - ringAvg)
                        )
                        val diagHits = diagDiffs.count { it > 45f }

                        // Verify cardinal midpoints are closer to background than center
                        val cardDiffs = listOf(
                            abs(luminance(bitmap.getPixel(cx, cy - d)) - ringAvg),
                            abs(luminance(bitmap.getPixel(cx, cy + d)) - ringAvg),
                            abs(luminance(bitmap.getPixel(cx - d, cy)) - ringAvg),
                            abs(luminance(bitmap.getPixel(cx + d, cy)) - ringAvg)
                        )
                        val cardAvg = cardDiffs.average().toFloat()

                        if (diagHits >= 3 && centerContrast > cardAvg + 20f) {
                            val score = centerContrast + diagDiffs.average().toFloat() - cardAvg
                            if (score > bestScore) {
                                bestScore = score
                                bestX = cx
                                bestY = cy
                            }
                        }
                    }
                }
                cx += 8
            }
            cy += 8
        }

        return if (bestScore > 95f && bestX >= 0) {
            PointF(bestX.toFloat(), bestY.toFloat())
        } else {
            null
        }
    }

    private fun luminance(pixel: Int): Int {
        return (Color.red(pixel) * 299 + Color.green(pixel) * 587 + Color.blue(pixel) * 114) / 1000
    }
}
