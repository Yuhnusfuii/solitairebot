package com.yuhnusfuii.solitairebot.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import com.yuhnusfuii.solitairebot.model.BoardState
import com.yuhnusfuii.solitairebot.model.DetectedCard
import com.yuhnusfuii.solitairebot.model.PileRect
import com.yuhnusfuii.solitairebot.model.Suit
import com.yuhnusfuii.solitairebot.model.TableauColumn
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * High-speed pure-Kotlin recognizer tuned for the green-felt / purple-back Klondike Solitaire UI.
 * Uses color segmentation + normalized glyph template matching (rendered at runtime with bold
 * geometric sans-serif font) + structural suit classification.
 */
class CardRecognizer {

    private val rankW = 16
    private val rankH = 22
    private val suitSize = 18

    private val rankTemplates: Map<Int, FloatArray> by lazy { buildRankTemplates() }
    private val suitTemplates: Map<Suit, FloatArray> by lazy { buildSuitTemplates() }

    // Calibrated normalized layout from 900x2000 reference screenshot
    private val defaultColLeftNorm = floatArrayOf(
        0.0278f, 0.1633f, 0.3000f, 0.4378f, 0.5767f, 0.7144f, 0.8522f
    )
    private val defaultColWidthNorm = 0.1233f
    private val defaultTopRowTopNorm = 0.1975f
    private val defaultTopRowBottomNorm = 0.2775f
    private val defaultTableauTopNorm = 0.3080f

    fun recognize(bitmap: Bitmap): BoardState {
        val w = bitmap.width
        val h = bitmap.height

        // Quick check: is this actually the green felt game screen?
        val isGame = checkIsGameScreen(bitmap, w, h)

        val colWidth = w * defaultColWidthNorm
        val cardHeight = colWidth * 1.53f
        val topRowTop = h * defaultTopRowTopNorm
        val topRowBottom = h * defaultTopRowBottomNorm
        val tableauTop = h * defaultTableauTopNorm

        val colRects = (0 until 7).map { i ->
            val left = w * defaultColLeftNorm[i]
            PileRect(left, tableauTop, left + colWidth, tableauTop + cardHeight)
        }

        // Top row rects
        val foundationRects = (0 until 4).map { i ->
            val left = colRects[i].left
            PileRect(left, topRowTop, left + colWidth, topRowBottom)
        }
        val wasteRect = PileRect(
            left = colRects[4].left,
            top = topRowTop,
            right = colRects[5].right,
            bottom = topRowBottom
        )
        val stockRect = PileRect(
            left = colRects[6].left,
            top = topRowTop,
            right = colRects[6].right,
            bottom = topRowBottom
        )

        if (!isGame) {
            return BoardState(
                foundations = List(4) { null },
                foundationRects = foundationRects,
                wasteCard = null,
                wasteRect = wasteRect,
                hasStock = false,
                stockRect = stockRect,
                columns = (0 until 7).map { i -> TableauColumn(i, 0, emptyList(), colRects[i]) },
                screenWidth = w,
                screenHeight = h,
                isGameScreen = false
            )
        }

        val foundations = foundationRects.map { rect -> recognizeCardInRect(bitmap, rect, useHeaderOnly = false) }
        val wasteCard = recognizeWasteCard(bitmap, wasteRect, colWidth)
        val hasStock = hasPurpleCardBack(bitmap, stockRect)

        val columns = (0 until 7).map { i ->
            recognizeTableauColumn(bitmap, i, colRects[i], cardHeight, h)
        }

        return BoardState(
            foundations = foundations,
            foundationRects = foundationRects,
            wasteCard = wasteCard,
            wasteRect = wasteRect,
            hasStock = hasStock,
            stockRect = stockRect,
            columns = columns,
            screenWidth = w,
            screenHeight = h,
            isGameScreen = true
        )
    }

    private fun checkIsGameScreen(bitmap: Bitmap, w: Int, h: Int): Boolean {
        var greenHits = 0
        val samples = listOf(
            0.50f to 0.62f,
            0.25f to 0.65f,
            0.75f to 0.65f,
            0.50f to 0.78f,
            0.15f to 0.52f,
            0.85f to 0.52f,
            0.50f to 0.14f
        )
        for ((nx, ny) in samples) {
            val c = bitmap.getPixel((w * nx).toInt().coerceIn(0, w - 1), (h * ny).toInt().coerceIn(0, h - 1))
            if (isGreenFelt(c)) greenHits++
        }
        return greenHits >= 4
    }

    private fun recognizeWasteCard(bitmap: Bitmap, wasteRect: PileRect, cardWidth: Float): DetectedCard? {
        // Waste pile may show 1 or up to 3 fanned cards horizontally; pick the rightmost white card face.
        val yMid = wasteRect.centerY.toInt().coerceIn(0, bitmap.height - 1)
        val xStart = wasteRect.left.toInt().coerceIn(0, bitmap.width - 1)
        val xEnd = wasteRect.right.toInt().coerceIn(0, bitmap.width - 1)

        var lastWhiteX = -1
        for (x in xEnd downTo xStart) {
            val c = bitmap.getPixel(x, yMid)
            if (isCardFace(c)) {
                lastWhiteX = x
                break
            }
        }
        if (lastWhiteX < 0) return null

        val rightEdge = lastWhiteX.toFloat()
        val leftEdge = (rightEdge - cardWidth * 0.92f).coerceAtLeast(wasteRect.left)
        if (rightEdge - leftEdge < cardWidth * 0.4f) return null

        val singleRect = PileRect(leftEdge, wasteRect.top, rightEdge, wasteRect.bottom)
        return recognizeCardInRect(bitmap, singleRect, useHeaderOnly = false)
    }

    private fun recognizeTableauColumn(
        bitmap: Bitmap,
        colIndex: Int,
        baseRect: PileRect,
        cardHeight: Float,
        screenH: Int
    ): TableauColumn {
        val left = baseRect.left.toInt().coerceIn(0, bitmap.width - 1)
        val right = baseRect.right.toInt().coerceIn(0, bitmap.width - 1)
        val cw = (right - left).coerceAtLeast(1)
        val top = baseRect.top.toInt().coerceIn(0, bitmap.height - 1)
        val scanBottom = (screenH * 0.86f).toInt().coerceIn(top + 10, bitmap.height - 1)
        val probeLeft = (left + cw * 0.12f).toInt().coerceIn(left, right)
        val probeRight = (right - cw * 0.12f).toInt().coerceIn(probeLeft, right)

        // Step 1: Count distinct purple face-down card bands from tableau top down to first real face-up card
        var hiddenBands = 0
        var prevPurple = false
        var purpleRun = 0
        var firstFaceTop = -1
        var whiteRunAfterPurple = 0

        var y = top
        while (y < scanBottom) {
            var whiteCount = 0
            var purpleCount = 0
            var total = 0
            var x = probeLeft
            while (x <= probeRight) {
                val p = bitmap.getPixel(x, y)
                if (isCardFace(p)) whiteCount++
                else if (isPurpleBack(p)) purpleCount++
                total++
                x += 4
            }
            val purpleRatio = if (total > 0) purpleCount.toFloat() / total else 0f
            val whiteRatio = if (total > 0) whiteCount.toFloat() / total else 0f

            if (purpleRatio > 0.45f) {
                purpleRun += 2
                whiteRunAfterPurple = 0
                if (!prevPurple && purpleRun >= 8) {
                    hiddenBands++
                    prevPurple = true
                }
            } else {
                purpleRun = 0
                prevPurple = false
                if (whiteRatio > 0.55f) {
                    whiteRunAfterPurple += 2
                    // A real face-up card has a tall white face band (NOT a 4px border between purple backs)
                    if (whiteRunAfterPurple >= 18) {
                        firstFaceTop = y - whiteRunAfterPurple + 2
                        break
                    }
                } else {
                    whiteRunAfterPurple = 0
                }
            }
            y += 2
        }

        if (firstFaceTop < 0) {
            return TableauColumn(colIndex, hiddenBands, emptyList(), baseRect)
        }

        // Step 2: Walk downward from firstFaceTop to find the real bottom edge of the column
        // (green felt below the last card)
        var colBottom = (firstFaceTop + cardHeight.toInt()).coerceAtMost(scanBottom)
        var lastWhiteY = firstFaceTop
        var greenRun = 0
        var ys = firstFaceTop
        while (ys < scanBottom) {
            var greenCount = 0
            var whiteCount = 0
            var total = 0
            var x = probeLeft
            while (x <= probeRight) {
                val p = bitmap.getPixel(x, ys)
                if (isGreenFelt(p)) greenCount++
                else if (isCardFace(p)) whiteCount++
                total++
                x += 4
            }
            if (total > 0 && whiteCount.toFloat() / total > 0.40f) {
                lastWhiteY = ys
                greenRun = 0
            } else if (total > 0 && greenCount.toFloat() / total > 0.70f) {
                greenRun += 2
                if (greenRun >= 10) {
                    colBottom = max(lastWhiteY, firstFaceTop + (cardHeight * 0.65f).toInt())
                    break
                }
            } else {
                greenRun = 0
            }
            ys += 2
        }

        // Step 3: Find EVERY real card top Y inside [firstFaceTop .. colBottom]
        // A real card header ALWAYS has:
        //   - A thin non-white rounded top border/shadow OR starts at firstFaceTop
        //   - A valid mini-rank ink cluster on the top-left (x: 0.04..0.34*cw)
        //   - A valid mini-suit ink cluster on the top-right (x: 0.64..0.96*cw)
        //   - BOTH same color (both red or both black)
        val minCardPitch = max(24, (cw * 0.30f).toInt())
        val cardTops = mutableListOf<Int>()
        cardTops.add(firstFaceTop)

        var scanY = firstFaceTop + minCardPitch
        val maxNextCardTop = colBottom - (cardHeight * 0.55f).toInt()
        while (scanY <= maxNextCardTop) {
            if (hasDualHeaderInk(bitmap, left, scanY, cw)) {
                // Refine upward slightly to catch the top of the card face
                var refined = scanY
                var ry = scanY
                while (ry > max(firstFaceTop + minCardPitch / 2, scanY - 12)) {
                    val pLeft = bitmap.getPixel(probeLeft, ry)
                    if (!isCardFace(pLeft)) {
                        refined = ry + 1
                        break
                    }
                    ry--
                }
                if (refined - cardTops.last() >= minCardPitch) {
                    cardTops.add(refined)
                    scanY = refined + minCardPitch
                    continue
                }
            }
            scanY += 4
        }

        // Step 4: Recognize each card in cardTops
        val detectedCards = mutableListOf<DetectedCard>()
        for (i in cardTops.indices) {
            val cardTop = cardTops[i].toFloat()
            val isBottomCard = (i == cardTops.lastIndex)
            val cardBottom = if (isBottomCard) {
                colBottom.toFloat()
            } else {
                cardTops[i + 1].toFloat()
            }
            val rect = PileRect(baseRect.left, cardTop, baseRect.right, cardBottom)
            val card = recognizeCardInRect(bitmap, rect, useHeaderOnly = !isBottomCard)
            if (card != null) {
                detectedCards.add(card)
            }
        }

        return TableauColumn(
            index = colIndex,
            hiddenCount = hiddenBands,
            cards = detectedCards,
            emptyRect = baseRect
        )
    }

    /**
     * Checks if a horizontal header band starting at [topY] contains BOTH a mini-rank
     * on the left (0.04..0.34*cw) AND a mini-suit on the right (0.64..0.96*cw) of the SAME color.
     * Rejects bottom halves of cards (below big center digits) and purple card borders.
     */
    private fun hasDualHeaderInk(bitmap: Bitmap, left: Int, topY: Int, cw: Int): Boolean {
        val hBand = (cw * 0.30f).toInt().coerceAtLeast(20)
        val y0 = (topY + 4).coerceIn(0, bitmap.height - 1)
        val y1 = (topY + hBand).coerceIn(y0, bitmap.height - 1)

        var lRed = 0; var lBlack = 0
        var rRed = 0; var rBlack = 0
        val lx0 = (left + cw * 0.04f).toInt().coerceIn(0, bitmap.width - 1)
        val lx1 = (left + cw * 0.34f).toInt().coerceIn(lx0, bitmap.width - 1)
        val rx0 = (left + cw * 0.64f).toInt().coerceIn(0, bitmap.width - 1)
        val rx1 = (left + cw * 0.96f).toInt().coerceIn(rx0, bitmap.width - 1)

        var y = y0
        while (y <= y1) {
            var x = lx0
            while (x <= lx1) {
                val p = bitmap.getPixel(x, y)
                if (isRedInk(p)) lRed++ else if (isBlackInk(p)) lBlack++
                x += 2
            }
            x = rx0
            while (x <= rx1) {
                val p = bitmap.getPixel(x, y)
                if (isRedInk(p)) rRed++ else if (isBlackInk(p)) rBlack++
                x += 2
            }
            y += 2
        }

        // Also reject if the top edge itself is purple (still in face-down stack)
        val midX = (left + cw / 2).coerceIn(0, bitmap.width - 1)
        if (isPurpleBack(bitmap.getPixel(midX, y0))) return false

        val bothRed = lRed >= 6 && rRed >= 6 && lRed > lBlack * 2 && rRed > rBlack * 2
        val bothBlack = lBlack >= 6 && rBlack >= 6 && lBlack > lRed * 2 && rBlack > rRed * 2
        return bothRed || bothBlack
    }

    private fun recognizeCardInRect(
        bitmap: Bitmap,
        rect: PileRect,
        useHeaderOnly: Boolean
    ): DetectedCard? {
        val left = rect.left.toInt().coerceIn(0, bitmap.width - 1)
        val right = rect.right.toInt().coerceIn(0, bitmap.width - 1)
        val top = rect.top.toInt().coerceIn(0, bitmap.height - 1)
        val bottom = rect.bottom.toInt().coerceIn(top + 8, bitmap.height - 1)
        val cw = right - left
        val ch = bottom - top
        if (cw < 30 || ch < 20) return null

        // Verify this rect is actually a white card face
        var faceSamples = 0
        var totalSamples = 0
        val syStep = max(2, ch / 6)
        val sxStep = max(2, cw / 6)
        var sy = top + 3
        while (sy < bottom - 3) {
            var sx = left + 3
            while (sx < right - 3) {
                if (isCardFace(bitmap.getPixel(sx, sy))) faceSamples++
                totalSamples++
                sx += sxStep
            }
            sy += syStep
        }
        if (totalSamples == 0 || faceSamples.toFloat() / totalSamples < 0.35f) return null

        // Determine ink color (Red vs Black) by scanning ink pixels inside the card
        var redPx = 0
        var blackPx = 0
        val scanH = if (useHeaderOnly) min(ch, (cw * 0.35f).toInt()) else ch
        var y = top + 4
        while (y < min(bottom - 4, top + scanH)) {
            var x = left + 4
            while (x < right - 4) {
                val p = bitmap.getPixel(x, y)
                if (isRedInk(p)) redPx++
                else if (isBlackInk(p)) blackPx++
                x += 2
            }
            y += 2
        }
        if (redPx + blackPx < 8) return null
        val isRed = redPx > blackPx

        // Detect Suit from top-right corner of card header (matches this game's layout cleanly)
        val suitLeft = left + (cw * 0.64f).toInt()
        val suitRight = right - (cw * 0.03f).toInt()
        val suitTop = top + 3
        val suitBottom = min(bottom - 2, top + (cw * 0.34f).toInt())
        val suit = classifySuit(bitmap, suitLeft, suitTop, suitRight, suitBottom, isRed)

        // Detect Rank:
        // If bottom (full) card, use the large centered rank for ultra-high accuracy!
        // If header-only (stacked card), use the top-left mini rank.
        val (rank, conf) = if (!useHeaderOnly && ch > cw * 0.85f) {
            val rLeft = left + (cw * 0.14f).toInt()
            val rRight = right - (cw * 0.10f).toInt()
            val rTop = top + (ch * 0.25f).toInt()
            val rBottom = bottom - (ch * 0.18f).toInt()
            classifyRank(bitmap, rLeft, rTop, rRight, rBottom, isRed)
        } else {
            val rLeft = left + (cw * 0.04f).toInt()
            val rRight = left + (cw * 0.38f).toInt()
            val rTop = top + 2
            val rBottom = min(bottom - 1, top + (cw * 0.34f).toInt())
            classifyRank(bitmap, rLeft, rTop, rRight, rBottom, isRed)
        }

        if (rank == 0) return null

        return DetectedCard(
            rank = rank,
            suit = suit,
            centerX = rect.centerX,
            centerY = if (useHeaderOnly) rect.top + cw * 0.18f else rect.centerY,
            topY = rect.top,
            bottomY = rect.bottom,
            confidence = conf
        )
    }

    private fun extractTightBinaryMask(
        bitmap: Bitmap,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        isRed: Boolean
    ): Pair<Array<BooleanArray>, Pair<Int, Int>>? {
        val x0 = left.coerceIn(0, bitmap.width - 1)
        val x1 = right.coerceIn(x0 + 1, bitmap.width - 1)
        val y0 = top.coerceIn(0, bitmap.height - 1)
        val y1 = bottom.coerceIn(y0 + 1, bitmap.height - 1)

        var minX = x1
        var maxX = x0
        var minY = y1
        var maxY = y0
        var count = 0

        for (y in y0..y1) {
            for (x in x0..x1) {
                val p = bitmap.getPixel(x, y)
                val ink = if (isRed) isRedInk(p) else isBlackInk(p)
                if (ink) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    count++
                }
            }
        }
        if (count < 6 || maxX <= minX || maxY <= minY) return null

        val bw = maxX - minX + 1
        val bh = maxY - minY + 1
        val mask = Array(bh) { y ->
            BooleanArray(bw) { x ->
                val p = bitmap.getPixel(minX + x, minY + y)
                if (isRed) isRedInk(p) else isBlackInk(p)
            }
        }
        return mask to (bw to bh)
    }

    private fun classifySuit(
        bitmap: Bitmap,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        isRed: Boolean
    ): Suit {
        val extracted = extractTightBinaryMask(bitmap, left, top, right, bottom, isRed)
            ?: return if (isRed) Suit.HEARTS else Suit.SPADES

        val (mask, dims) = extracted
        val (bw, bh) = dims
        val vec = resampleMask(mask, bw, bh, suitSize, suitSize)

        val candidates = if (isRed) listOf(Suit.HEARTS, Suit.DIAMONDS) else listOf(Suit.SPADES, Suit.CLUBS)
        val aspect = bw.toFloat() / max(1, bh).toFloat()

        // Fast, rock-solid geometric classification for Red suits:
        // Hearts are wider than tall (aspect ~1.10-1.22) with wide top lobes & center dip.
        // Diamonds are taller than wide (aspect ~0.72-0.85) with a sharp pointed top.
        if (isRed) {
            val topWidth = rowWidthRatio(mask, bw, (bh * 0.15f).toInt().coerceIn(0, bh - 1))
            val midWidth = rowWidthRatio(mask, bw, (bh * 0.50f).toInt().coerceIn(0, bh - 1))
            val dip = topCenterDipRatio(mask, bw, bh)
            val heartScore = (aspect - 0.94f) * 2.5f + (topWidth - midWidth * 0.55f) * 1.2f + dip * 0.8f
            return if (heartScore >= 0f) Suit.HEARTS else Suit.DIAMONDS
        }

        // For Black suits: combine ZNCC template similarity + top lobe width ratio
        var bestSuit = candidates.first()
        var bestScore = -10f
        val topWidth = rowWidthRatio(mask, bw, (bh * 0.16f).toInt().coerceIn(0, bh - 1))
        val midWidth = rowWidthRatio(mask, bw, (bh * 0.56f).toInt().coerceIn(0, bh - 1))
        val topToMid = topWidth / max(0.05f, midWidth)

        for (suit in candidates) {
            val tmpl = suitTemplates[suit] ?: continue
            var score = znccSimilarity(vec, tmpl)
            if (suit == Suit.CLUBS && topToMid > 0.44f) score += 0.25f
            if (suit == Suit.SPADES && topToMid <= 0.44f) score += 0.25f
            if (score > bestScore) {
                bestScore = score
                bestSuit = suit
            }
        }
        return bestSuit
    }

    private fun classifyRank(
        bitmap: Bitmap,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        isRed: Boolean
    ): Pair<Int, Float> {
        val extracted = extractTightBinaryMask(bitmap, left, top, right, bottom, isRed)
            ?: return 0 to 0f

        val (mask, dims) = extracted
        val (bw, bh) = dims

        // "10" is the ONLY rank made of two separate horizontal ink blobs ('1' and '0')
        if (hasVerticalSplitGap(mask, bw, bh)) {
            return 10 to 0.95f
        }

        val vec = resampleMask(mask, bw, bh, rankW, rankH)

        var bestRank = 0
        var bestScore = -10f
        for ((rank, tmpl) in rankTemplates) {
            if (rank == 10) continue // already checked above via vertical split gap
            val score = znccSimilarity(vec, tmpl)
            if (score > bestScore) {
                bestScore = score
                bestRank = rank
            }
        }
        return if (bestScore >= 0.25f) bestRank to bestScore else 0 to bestScore
    }

    /** Returns true if the glyph mask has a clean vertical white gap separating '1' and '0'. */
    private fun hasVerticalSplitGap(mask: Array<BooleanArray>, bw: Int, bh: Int): Boolean {
        if (bw < bh * 0.72f) return false
        val xStart = (bw * 0.20f).toInt()
        val xEnd = (bw * 0.58f).toInt()
        for (x in xStart..xEnd) {
            var anyInk = false
            for (y in 0 until bh) {
                if (mask[y][x]) {
                    anyInk = true
                    break
                }
            }
            if (!anyInk) {
                // Ensure there is ink on BOTH sides of the gap
                val leftHas = (0 until x).any { lx -> (0 until bh).any { y -> mask[y][lx] } }
                val rightHas = (x + 1 until bw).any { rx -> (0 until bh).any { y -> mask[y][rx] } }
                if (leftHas && rightHas) return true
            }
        }
        return false
    }

    private fun topCenterDipRatio(mask: Array<BooleanArray>, bw: Int, bh: Int): Float {
        val midX = bw / 2
        val leftX = (bw * 0.25f).toInt().coerceIn(0, bw - 1)
        val rightX = (bw * 0.75f).toInt().coerceIn(0, bw - 1)
        val checkH = max(2, bh / 4)

        var centerInk = 0
        var sideInk = 0
        for (y in 0 until checkH) {
            if (mask[y][midX]) centerInk++
            if (mask[y][leftX]) sideInk++
            if (mask[y][rightX]) sideInk++
        }
        // Hearts have more ink on the left/right lobes than directly at top-center
        return ((sideInk / 2f) - centerInk) / checkH.toFloat()
    }

    private fun rowWidthRatio(mask: Array<BooleanArray>, bw: Int, row: Int): Float {
        var minX = bw
        var maxX = -1
        for (x in 0 until bw) {
            if (mask[row][x]) {
                if (x < minX) minX = x
                if (x > maxX) maxX = x
            }
        }
        return if (maxX >= minX) (maxX - minX + 1).toFloat() / bw.toFloat() else 0f
    }

    private fun resampleMask(
        mask: Array<BooleanArray>,
        bw: Int,
        bh: Int,
        outW: Int,
        outH: Int
    ): FloatArray {
        val vec = FloatArray(outW * outH)
        for (oy in 0 until outH) {
            val yStart = (oy * bh) / outH
            val yEnd = max(yStart + 1, ((oy + 1) * bh) / outH).coerceAtMost(bh)
            for (ox in 0 until outW) {
                val xStart = (ox * bw) / outW
                val xEnd = max(xStart + 1, ((ox + 1) * bw) / outW).coerceAtMost(bw)
                var sum = 0
                var count = 0
                for (y in yStart until yEnd) {
                    for (x in xStart until xEnd) {
                        if (mask[y][x]) sum++
                        count++
                    }
                }
                vec[oy * outW + ox] = if (count > 0) sum.toFloat() / count else 0f
            }
        }
        return vec
    }

    /** Zero-mean Normalized Cross-Correlation (ZNCC): penalizes both missing and extra ink. */
    private fun znccSimilarity(a: FloatArray, b: FloatArray): Float {
        val n = a.size
        if (n == 0) return 0f
        var sumA = 0f
        var sumB = 0f
        for (i in 0 until n) {
            sumA += a[i]
            sumB += b[i]
        }
        val meanA = sumA / n
        val meanB = sumB / n
        var num = 0f
        var da = 0f
        var db = 0f
        for (i in 0 until n) {
            val xa = a[i] - meanA
            val xb = b[i] - meanB
            num += xa * xb
            da += xa * xa
            db += xb * xb
        }
        val denom = sqrt(da * db)
        return if (denom > 1e-6f) num / denom else 0f
    }

    private fun hasPurpleCardBack(bitmap: Bitmap, rect: PileRect): Boolean {
        val x0 = rect.left.toInt().coerceIn(0, bitmap.width - 1)
        val x1 = rect.right.toInt().coerceIn(0, bitmap.width - 1)
        val y0 = rect.top.toInt().coerceIn(0, bitmap.height - 1)
        val y1 = rect.bottom.toInt().coerceIn(0, bitmap.height - 1)
        var hits = 0
        var total = 0
        var y = y0 + 10
        while (y < y1 - 10) {
            var x = x0 + 10
            while (x < x1 - 10) {
                if (isPurpleBack(bitmap.getPixel(x, y))) hits++
                total++
                x += 8
            }
            y += 8
        }
        return total > 0 && hits.toFloat() / total > 0.30f
    }

    private fun isGreenFelt(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return g > 90 && g > r + 40 && g > b + 20
    }

    private fun isCardFace(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r > 195 && g > 200 && b > 215 && abs(r - b) < 40
    }

    private fun isPurpleBack(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return b > 170 && b > g + 45 && r > 105 && r < 220 && g < 165
    }

    private fun isRedInk(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r > 160 && (r - g) > 65 && (r - b) > 55
    }

    private fun isBlackInk(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r < 115 && g < 120 && b < 160 && (r + g + b) < 350
    }

    private fun buildRankTemplates(): Map<Int, FloatArray> {
        val labels = listOf(
            1 to "A", 2 to "2", 3 to "3", 4 to "4", 5 to "5",
            6 to "6", 7 to "7", 8 to "8", 9 to "9", 10 to "10",
            11 to "J", 12 to "Q", 13 to "K"
        )
        val map = mutableMapOf<Int, FloatArray>()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 54f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        for ((rank, label) in labels) {
            map[rank] = renderTextTemplate(label, paint, rankW, rankH)
        }
        return map
    }

    private fun buildSuitTemplates(): Map<Suit, FloatArray> {
        val map = mutableMapOf<Suit, FloatArray>()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 46f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        for (suit in Suit.entries) {
            map[suit] = renderTextTemplate(suit.symbol, paint, suitSize, suitSize)
        }
        return map
    }

    private fun renderTextTemplate(text: String, paint: Paint, outW: Int, outH: Int): FloatArray {
        val size = 80
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val bounds = Rect()
        paint.getTextBounds(text, 0, text.length, bounds)
        val x = size / 2f
        val y = size / 2f - bounds.exactCenterY()
        canvas.drawText(text, x, y, paint)

        // Tight crop
        var minX = size
        var maxX = 0
        var minY = size
        var maxY = 0
        for (py in 0 until size) {
            for (px in 0 until size) {
                val lum = Color.red(bmp.getPixel(px, py))
                if (lum < 200) {
                    if (px < minX) minX = px
                    if (px > maxX) maxX = px
                    if (py < minY) minY = py
                    if (py > maxY) maxY = py
                }
            }
        }
        if (maxX <= minX || maxY <= minY) {
            bmp.recycle()
            return FloatArray(outW * outH)
        }
        val bw = maxX - minX + 1
        val bh = maxY - minY + 1
        val mask = Array(bh) { py ->
            BooleanArray(bw) { px ->
                Color.red(bmp.getPixel(minX + px, minY + py)) < 200
            }
        }
        bmp.recycle()
        return resampleMask(mask, bw, bh, outW, outH)
    }
}
