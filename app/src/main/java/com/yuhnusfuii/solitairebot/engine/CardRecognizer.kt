package com.yuhnusfuii.solitairebot.engine

import com.yuhnusfuii.solitairebot.model.BoardState
import com.yuhnusfuii.solitairebot.model.DetectedCard
import com.yuhnusfuii.solitairebot.model.PileRect
import com.yuhnusfuii.solitairebot.model.Popup
import com.yuhnusfuii.solitairebot.model.Suit
import com.yuhnusfuii.solitairebot.model.TableauColumn
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Reads the green-felt / purple-back Klondike board.
 *
 * Every face-up card is located by its header (small rank on the left, small suit on the right at
 * the same height, same ink colour). Glyphs are compared with masks cut from the game itself, and a
 * face-up run is read as a whole: it must descend by one and alternate colours, so one blurry glyph
 * is corrected by its neighbours. Anything inconsistent marks the board [BoardState.unreadable]
 * instead of being silently dropped.
 */
class CardRecognizer {

    // Normalized layout calibrated on the real game (1080x2400 and 900x2000 give the same values)
    private val colLeftNorm = floatArrayOf(0.0250f, 0.1625f, 0.3000f, 0.4375f, 0.5755f, 0.7135f, 0.8515f)
    private val cardWidthNorm = 0.1240f
    private val topRowTopNorm = 0.1950f
    private val topRowBottomNorm = 0.2800f
    private val tableauTopNorm = 0.3080f
    private val tableauLimitNorm = 0.80f

    private class Header(val top: Int, val inkTop: Int, val inkBottom: Int, val isRed: Boolean)
    /** Ink coverage (0..1) per pixel; soft edges keep small glyphs distinguishable. */
    private class Mask(val w: Int, val h: Int, val ink: FloatArray)
    private class SuitGuess(val suit: Suit, val margin: Float)
    private class PileRead(val cards: List<DetectedCard>, val ok: Boolean)

    fun recognize(img: PixelImage): BoardState {
        val w = img.width
        val h = img.height
        val cw = w * cardWidthNorm
        val cardH = cw * 1.53f
        val tableauTop = h * tableauTopNorm
        val rowTop = h * topRowTopNorm
        val rowBottom = h * topRowBottomNorm

        val colRects = colLeftNorm.map { PileRect(w * it, tableauTop, w * it + cw, tableauTop + cardH) }
        val foundationRects = (0 until 4).map { PileRect(colRects[it].left, rowTop, colRects[it].right, rowBottom) }
        val wasteRect = PileRect(colRects[4].left, rowTop, colRects[5].right, rowBottom)
        val stockRect = PileRect(colRects[6].left, rowTop, colRects[6].right, rowBottom)

        if (!isGameScreen(img, colRects)) {
            val (popup, replay) = popupOn(img)
            return BoardState(
                List(4) { null }, foundationRects, null, wasteRect, false, stockRect,
                colRects.mapIndexed { i, r -> TableauColumn(i, 0, emptyList(), r) },
                w, h, isGameScreen = false, popup = popup, replayButton = replay
            )
        }

        val doubtful = HashSet<Int>()
        val foundations = foundationRects.mapIndexed { i, r ->
            val read = readTopRowCard(img, r.left, cw, rowTop, rowBottom)
            if (!read.ok) doubtful += i
            read.cards.lastOrNull()
        }

        val (waste, fan) = readWaste(img, wasteRect, cw)
        if (!waste.ok) doubtful += BoardState.WASTE

        val columns = colRects.mapIndexed { i, r ->
            val (column, ok) = readColumn(img, i, r, cw, cardH)
            if (!ok) doubtful += BoardState.COLUMN + i
            column
        }

        val board = BoardState(
            foundations, foundationRects, waste.cards.lastOrNull(), wasteRect,
            purpleRatio(img, stockRect) > 0.30f, stockRect, columns, w, h
        )
        return board.copy(unreadable = doubtful.isNotEmpty() || hasDuplicates(board), doubtful = doubtful, wasteFan = if (board.wasteCard == null) 0 else fan)
    }

    /** The narrow felt gutters between columns are visible on every board, however long the columns are. */
    private fun isGameScreen(img: PixelImage, cols: List<PileRect>): Boolean {
        var green = 0
        var total = 0
        for (i in 0 until 6) {
            val x = ((cols[i].right + cols[i + 1].left) / 2f).toInt()
            for (step in 0..8) {
                if (isFelt(img[x, (img.height * (0.32f + step * 0.05f)).toInt()])) green++
                total++
            }
        }
        return green >= total * 0.8f
    }

    /** The game darkens the table behind its own windows; an ad covers it completely. */
    private fun popupOn(img: PixelImage): Pair<Popup, PileRect?> {
        fun share(y: Float, x0: Float, x1: Float, test: (Int) -> Boolean): Float =
            (0..20).count { test(img[(img.width * (x0 + (x1 - x0) * it / 20f)).toInt(), (img.height * y).toInt()]) } / 21f

        val table = (0..6).map { share(0.70f + it * 0.02f, 0.03f, 0.75f, ::isDarkFelt) }
        if (table.average() < 0.85) return Popup.NONE to null
        // "NO MOVES!" on a golden ribbon across the screen...
        if ((0..8).count { share(0.40f + it * 0.01f, 0.18f, 0.82f, ::isGold) >= 0.7f } >= 2) return Popup.NO_MOVES to null
        // ...followed by "OH NO!" with a green button above a blue one
        val green = (0..12).any { share(0.36f + it * 0.01f, 0.30f, 0.70f, ::isGreenButton) >= 0.8f }
        val blue = (0..12).map { 0.46f + it * 0.01f }.filter { share(it, 0.30f, 0.70f, ::isBlueButton) >= 0.8f }
        if (!green || blue.isEmpty()) return Popup.DIALOG to null
        return Popup.NO_MOVES to PileRect(img.width * 0.3f, img.height * blue.first(), img.width * 0.7f, img.height * blue.last())
    }

    private fun hasDuplicates(board: BoardState): Boolean {
        val seen = HashSet<Int>()
        val shown = board.columns.flatMap { it.cards } + listOfNotNull(board.wasteCard)
        for (c in shown) {
            // Also impossible: a card still in play although its foundation already passed it
            if (!seen.add(c.suit.ordinal * 13 + c.rank) || c.rank <= board.foundationRankFor(c.suit)) return true
        }
        val suits = board.foundations.mapNotNull { it?.suit }
        return suits.size != suits.toSet().size
    }

    // ---- piles -------------------------------------------------------------------------------

    private fun readTopRowCard(img: PixelImage, left: Float, cw: Float, top: Float, bottom: Float): PileRead {
        if (faceRatio(img, left + cw * 0.1f, left + cw * 0.9f, top + cw * 0.1f, bottom - cw * 0.1f) < 0.35f) {
            return PileRead(emptyList(), true)
        }
        val headers = findHeaders(img, left, cw, (top - cw * 0.12f).toInt(), (top + cw * 0.6f).toInt())
        if (headers.isEmpty()) return PileRead(emptyList(), false)
        val rect = PileRect(left, headers[0].top.toFloat(), left + cw, headers[0].top + cw * 1.53f)
        return readRun(img, headers.take(1), rect, cw)
    }

    /** The playable waste card is the rightmost one; the cards fanned beneath it stick out to the left. */
    private fun readWaste(img: PixelImage, rect: PileRect, cw: Float): Pair<PileRead, Int> {
        fun white(x: Int) = faceRatio(img, x.toFloat(), x + 1f, rect.top + cw * 0.15f, rect.bottom - cw * 0.15f) >= 0.6f
        var x = (rect.right + cw * 0.06f).toInt()
        val minX = (rect.left + cw * 0.6f).toInt()
        while (x > minX && !white(x)) x--
        if (x <= minX) return PileRead(emptyList(), true) to 0
        val left = x + 1 - cw
        var fanLeft = (rect.left - cw * 0.06f).toInt()
        while (fanLeft < left && !white(fanLeft)) fanLeft++
        val fan = ((left - fanLeft) / (cw * FAN_PITCH)).roundToInt().coerceIn(0, 2) + 1
        return readTopRowCard(img, left, cw, rect.top, rect.bottom) to fan
    }

    private fun readColumn(img: PixelImage, index: Int, rect: PileRect, cw: Float, cardH: Float): Pair<TableauColumn, Boolean> {
        val limit = (img.height * tableauLimitNorm).toInt()
        val headers = findHeaders(img, rect.left, cw, (rect.top - cw * 0.12f).toInt(), limit)
        val hiddenEnd = headers.firstOrNull()?.top ?: (rect.top + cw * 1.6f + cardH).toInt()
        val hidden = countHidden(img, rect, cw, hiddenEnd)
        if (headers.isEmpty()) {
            val face = faceRatio(img, rect.left + cw * 0.1f, rect.right - cw * 0.1f, rect.top, rect.top + cw * 1.2f)
            return TableauColumn(index, hidden, emptyList(), rect) to (hidden == 0 && face < 0.3f)
        }
        val read = readRun(img, headers, rect, cw)
        // Score popups and flying cards can cover a header. Then the run starts too low for the number
        // of face-down cards above it, or has a hole in its even spacing.
        val anchored = headers[0].top - rect.top < hidden * cw * HIDDEN_PITCH + cw * 0.15f
        val gaps = headers.zipWithNext { a, b -> b.top - a.top }
        val even = gaps.isEmpty() || gaps.max() - gaps.min() < cw * 0.12f && gaps.max() < cw * 0.6f
        return TableauColumn(index, hidden, read.cards, rect) to (read.ok && anchored && even)
    }

    private fun countHidden(img: PixelImage, rect: PileRect, cw: Float, end: Int): Int {
        val minRun = max(4, (cw * 0.07f).toInt())
        return listOf(0.38f, 0.5f, 0.62f).map { fx ->
            val x = (rect.left + cw * fx).toInt()
            var bands = 0
            var run = 0
            for (y in rect.top.toInt() until end) {
                if (isPurpleBack(img[x, y])) {
                    if (++run == minRun) bands++
                } else {
                    run = 0
                }
            }
            bands
        }.sorted()[1]
    }

    // ---- headers -----------------------------------------------------------------------------

    private fun findHeaders(img: PixelImage, left: Float, cw: Float, y0: Int, y1: Int): List<Header> {
        val ranks = inkRuns(img, (left + cw * 0.04f).toInt(), (left + cw * 0.36f).toInt(), y0, y1, cw)
        val suits = inkRuns(img, (left + cw * 0.64f).toInt(), (left + cw * 0.96f).toInt(), y0, y1, cw)
        val out = mutableListOf<Header>()
        for (s in suits) {
            val r = ranks.firstOrNull { abs(it.first - s.first) < cw * 0.07f && abs(it.last - s.last) < cw * 0.09f } ?: continue
            // The middle of a header is blank card face
            if (faceRatio(img, left + cw * 0.44f, left + cw * 0.6f, r.first.toFloat(), r.last + 1f) < 0.7f) continue
            var red = 0
            var black = 0
            for (y in s) for (x in (left + cw * 0.64f).toInt()..(left + cw * 0.96f).toInt()) {
                val p = img[x, y]
                if (isRedInk(p)) red++ else if (isBlackInk(p)) black++
            }
            out += Header((r.first - cw * 0.1f).toInt(), minOf(r.first, s.first), max(r.last, s.last), red > black)
        }
        return out
    }

    /** Vertical extents of ink clusters whose height fits a small header glyph. */
    private fun inkRuns(img: PixelImage, x0: Int, x1: Int, y0: Int, y1: Int, cw: Float): List<IntRange> {
        val out = mutableListOf<IntRange>()
        var start = -1
        var last = -1
        for (y in y0..y1 + 3) {
            var ink = 0
            if (y <= y1) for (x in x0..x1) {
                val p = img[x, y]
                if (isRedInk(p) || isBlackInk(p)) ink++
            }
            if (ink >= 2) {
                if (start < 0) start = y
                last = y
            } else if (start >= 0 && y - last > 2) {
                val height = last - start + 1
                if (height >= cw * 0.13f && height <= cw * 0.30f) out += start..last
                start = -1
            }
        }
        return out
    }

    // ---- glyphs ------------------------------------------------------------------------------

    private fun readRun(img: PixelImage, headers: List<Header>, rect: PileRect, cw: Float): PileRead {
        val scores = headers.mapIndexed { i, hd -> rankScores(img, hd, rect.left, cw, full = i == headers.lastIndex) }
        val n = headers.size

        var bestBase = 0
        var bestMean = -1f
        for (base in n..13) {
            var sum = 0f
            for (i in 0 until n) sum += scores[i][base - i]
            if (sum / n > bestMean) {
                bestMean = sum / n
                bestBase = base
            }
        }
        if (bestBase == 0) return PileRead(emptyList(), false)

        var ok = bestMean >= 0.55f
        for (i in 0 until n) {
            // A glyph that is clearly something else means a header was missed: do not guess
            val own = (1..13).maxByOrNull { scores[i][it] } ?: 0
            if (own != bestBase - i && scores[i][own] > 0.85f && scores[i][own] - scores[i][bestBase - i] > 0.2f) ok = false
            if (i > 0 && headers[i].isRed == headers[i - 1].isRed) ok = false
        }

        val cards = headers.mapIndexed { i, hd ->
            val bottom = if (i == n - 1) hd.top + cw * 1.53f else headers[i + 1].top.toFloat()
            val suit = classifySuit(img, hd, rect.left, cw)
            if (suit.margin < 0.05f) ok = false
            DetectedCard(
                rank = bestBase - i,
                suit = suit.suit,
                centerX = rect.centerX,
                centerY = if (i == n - 1) hd.top + cw * 0.76f else (hd.top + bottom) / 2f,
                topY = hd.top.toFloat(),
                bottomY = bottom,
                confidence = scores[i][bestBase - i]
            )
        }
        return PileRead(cards, ok)
    }

    /** Similarity per rank (index 1..13); a fully visible card also uses its large centre glyph. */
    private fun rankScores(img: PixelImage, hd: Header, left: Float, cw: Float, full: Boolean): FloatArray {
        val small = scoreRankMask(
            extract(img, (left + cw * 0.03f).toInt(), hd.inkTop - 2, (left + cw * 0.42f).toInt(), hd.inkBottom + 2, hd.isRed)
        )
        if (!full) return small
        val big = scoreRankMask(
            extract(
                img, (left + cw * 0.10f).toInt(), (hd.top + cw * 0.34f).toInt(),
                (left + cw * 0.92f).toInt(), (hd.top + cw * 1.15f).toInt(), hd.isRed
            )
        )
        // Court cards may show a picture instead of a letter: only trust a glyph-like centre
        if (big.max() < 0.75f) return small
        return FloatArray(14) { small[it] * 0.4f + big[it] * 0.6f }
    }

    private fun scoreRankMask(mask: Mask?): FloatArray {
        val out = FloatArray(14)
        if (mask == null) return out
        val vec = resample(mask, GlyphTemplates.RANK_W, GlyphTemplates.RANK_H)
        val aspect = mask.w.toFloat() / mask.h
        for (t in GlyphTemplates.ranks) {
            val s = zncc(vec, t.cells) - 0.3f * abs(ln(aspect / t.aspect))
            if (s > out[t.label]) out[t.label] = s
        }
        return out
    }

    private fun classifySuit(img: PixelImage, hd: Header, left: Float, cw: Float): SuitGuess {
        val options = if (hd.isRed) listOf(Suit.HEARTS, Suit.DIAMONDS) else listOf(Suit.SPADES, Suit.CLUBS)
        val mask = extract(img, (left + cw * 0.62f).toInt(), hd.inkTop - 2, (left + cw * 0.97f).toInt(), hd.inkBottom + 2, hd.isRed)
            ?: return SuitGuess(options[0], 0f)
        val vec = resample(mask, GlyphTemplates.SUIT_SIZE, GlyphTemplates.SUIT_SIZE)
        // Both suits of a colour share most of their shape, so look only at the cells where they differ:
        // 0 is exactly the first suit, 1 exactly the second
        val a = GlyphTemplates.suits.first { it.label == options[0] }.cells
        val b = GlyphTemplates.suits.first { it.label == options[1] }.cells
        var num = 0f
        var den = 0f
        for (i in vec.indices) {
            num += (vec[i] - a[i]) * (b[i] - a[i])
            den += (b[i] - a[i]) * (b[i] - a[i])
        }
        val t = num / den
        return SuitGuess(if (t < 0.5f) options[0] else options[1], abs(t - 0.5f))
    }

    /** Tight ink mask of the window, ignoring specks and fragments of neighbouring artwork. */
    private fun extract(img: PixelImage, x0: Int, y0: Int, x1: Int, y1: Int, red: Boolean): Mask? {
        val w = x1 - x0 + 1
        val h = y1 - y0 + 1
        if (w < 3 || h < 3) return null
        val ink = BooleanArray(w * h) {
            val p = img[x0 + it % w, y0 + it / w]
            if (red) isRedInk(p) else isBlackInk(p)
        }
        val label = IntArray(w * h)
        val sizes = mutableListOf(0)
        val stack = IntArray(w * h)
        for (s in ink.indices) {
            if (!ink[s] || label[s] != 0) continue
            val id = sizes.size
            var sp = 0
            var size = 0
            stack[sp++] = s
            label[s] = id
            while (sp > 0) {
                val c = stack[--sp]
                size++
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = c % w + dx
                    val ny = c / w + dy
                    if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                    val ni = ny * w + nx
                    if (ink[ni] && label[ni] == 0) {
                        label[ni] = id
                        stack[sp++] = ni
                    }
                }
            }
            sizes += size
        }
        val keep = max(6, sizes.max() / 10)
        var minX = w
        var maxX = -1
        var minY = h
        var maxY = -1
        for (i in label.indices) {
            if (label[i] == 0 || sizes[label[i]] < keep) continue
            minX = minOf(minX, i % w); maxX = max(maxX, i % w)
            minY = minOf(minY, i / w); maxY = max(maxY, i / w)
        }
        if (maxX - minX < 2 || maxY - minY < 2) return null
        val mw = maxX - minX + 1
        val mh = maxY - minY + 1
        return Mask(mw, mh, FloatArray(mw * mh) {
            val x = minX + it % mw
            val y = minY + it / mw
            val l = label[y * w + x]
            if (l != 0 && sizes[l] < keep) 0f else coverage(img[x0 + x, y0 + y], red)
        })
    }

    /** Area-weighted scaling, so the result hardly depends on the screen resolution. */
    private fun resample(m: Mask, outW: Int, outH: Int): FloatArray = FloatArray(outW * outH) { i ->
        val x0 = (i % outW) * m.w / outW.toFloat()
        val x1 = (i % outW + 1) * m.w / outW.toFloat()
        val y0 = (i / outW) * m.h / outH.toFloat()
        val y1 = (i / outW + 1) * m.h / outH.toFloat()
        var sum = 0f
        for (y in y0.toInt() until minOf(m.h, ceil(y1).toInt())) {
            val wy = minOf(y1, y + 1f) - max(y0, y.toFloat())
            for (x in x0.toInt() until minOf(m.w, ceil(x1).toInt())) {
                sum += wy * (minOf(x1, x + 1f) - max(x0, x.toFloat())) * m.ink[y * m.w + x]
            }
        }
        sum / ((x1 - x0) * (y1 - y0))
    }

    /** Zero-mean normalized cross-correlation: penalizes both missing and extra ink. */
    private fun zncc(a: FloatArray, b: FloatArray): Float {
        val ma = a.average().toFloat()
        val mb = b.average().toFloat()
        var num = 0f
        var da = 0f
        var db = 0f
        for (i in a.indices) {
            val xa = a[i] - ma
            val xb = b[i] - mb
            num += xa * xb
            da += xa * xa
            db += xb * xb
        }
        val d = sqrt(da * db)
        return if (d > 1e-6f) num / d else 0f
    }

    // ---- colours -----------------------------------------------------------------------------

    private inline fun ratio(img: PixelImage, x0: Float, x1: Float, y0: Float, y1: Float, test: (Int) -> Boolean): Float {
        var hits = 0
        var total = 0
        for (y in y0.toInt() until max(y0.toInt() + 1, y1.toInt()) step 2) {
            for (x in x0.toInt() until max(x0.toInt() + 1, x1.toInt()) step 2) {
                if (test(img[x, y])) hits++
                total++
            }
        }
        return hits.toFloat() / total
    }

    private fun faceRatio(img: PixelImage, x0: Float, x1: Float, y0: Float, y1: Float) =
        ratio(img, x0, x1, y0, y1, ::isCardFace)

    private fun purpleRatio(img: PixelImage, r: PileRect) =
        ratio(img, r.left + 10, r.right - 10, r.top + 10, r.bottom - 10, ::isPurpleBack)

    private fun red(p: Int) = (p shr 16) and 0xFF
    private fun green(p: Int) = (p shr 8) and 0xFF
    private fun blue(p: Int) = p and 0xFF

    private fun isFelt(p: Int) = green(p) > 90 && green(p) > red(p) + 40 && green(p) > blue(p) + 20

    private fun isDarkFelt(p: Int) = green(p) in 50..130 && red(p) < 25 && green(p) > blue(p) + 15

    private fun isGold(p: Int) = red(p) > 180 && green(p) in 110..235 && blue(p) < 110 && red(p) > blue(p) + 100

    private fun isGreenButton(p: Int) = green(p) > 130 && green(p) > red(p) + 60 && green(p) > blue(p) + 50

    private fun isBlueButton(p: Int) = blue(p) > 225 && green(p) > 150 && red(p) < 140

    private fun isCardFace(p: Int) =
        red(p) > 190 && green(p) > 200 && blue(p) > 215 && abs(red(p) - blue(p)) < 60

    private fun isPurpleBack(p: Int) =
        blue(p) > 170 && blue(p) > green(p) + 45 && red(p) in 85..225 && green(p) < 175

    private fun isRedInk(p: Int) = red(p) > 160 && red(p) - green(p) > 65 && red(p) - blue(p) > 55

    private fun coverage(p: Int, red: Boolean) =
        (if (red) (225 - green(p)) / 140f else (225 - red(p)) / 165f).coerceIn(0f, 1f)

    // Never greener than blue: shadows on the felt are dark too
    private fun isBlackInk(p: Int) =
        red(p) < 115 && green(p) < 120 && blue(p) < 160 && red(p) + green(p) + blue(p) < 350 &&
            green(p) <= blue(p) + 10

    private companion object {
        // Distances between overlapping cards, in card widths
        const val HIDDEN_PITCH = 0.235f
        const val FAN_PITCH = 0.53f
    }
}
