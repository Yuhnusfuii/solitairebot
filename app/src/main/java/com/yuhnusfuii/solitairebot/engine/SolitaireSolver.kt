package com.yuhnusfuii.solitairebot.engine

import com.yuhnusfuii.solitairebot.model.BoardState
import com.yuhnusfuii.solitairebot.model.BotMove
import com.yuhnusfuii.solitairebot.model.DetectedCard
import com.yuhnusfuii.solitairebot.model.PileRect
import com.yuhnusfuii.solitairebot.model.Suit

/**
 * Klondike player. Each turn it searches several moves ahead over everything it knows (the tableau,
 * the foundations and every stock card it has already seen) and plays the first move of the best plan.
 *
 * A move only counts as played once the board really changed; otherwise it is retried and finally
 * banned, so a dropped gesture never makes the bot skip a good move or repeat it forever.
 */
class SolitaireSolver {

    private class Move(val kind: Kind, val src: Int, val dst: Int, val card: Int)
    private enum class Kind { TABLEAU_TO_FOUNDATION, WASTE_TO_FOUNDATION, TABLEAU, WASTE_TO_TABLEAU, FOUNDATION_TO_TABLEAU }

    private class Node(
        val cols: Array<IntArray>,
        val found: IntArray,
        val waste: Set<Int>,
        val first: Move?,
        val depth: Int,
        val value: Float
    )

    // The value weights below were tuned on simulated deals (see KlondikeSim in the tests).

    /** Stock cards seen in the waste and not played yet. */
    private val knownStock = LinkedHashSet<Int>()
    private val banned = HashSet<String>()
    private val visited = HashSet<String>()
    private val seenThisCycle = HashSet<Int>()

    private var lastBoardSig = ""
    private var lastMoveSig = ""
    private var attempt = 0
    private var stockFails = 0
    private var tapUnreliable = false
    private var lastFoundationSum = 0
    private var lastWasteTop = -1
    private var drawsSinceProgress = 0
    private var cycleDone = false
    private var minHidden = Int.MAX_VALUE
    private var maxOut = 0
    private var maxFound = 0

    fun reset() {
        knownStock.clear()
        banned.clear()
        lastBoardSig = ""
        lastMoveSig = ""
        attempt = 0
        stockFails = 0
        tapUnreliable = false
        lastFoundationSum = 0
        lastWasteTop = -1
        minHidden = Int.MAX_VALUE
        maxOut = 0
        maxFound = 0
        onProgress()
    }

    private fun onProgress() {
        banned.clear()
        visited.clear()
        seenThisCycle.clear()
        drawsSinceProgress = 0
        cycleDone = false
    }

    fun chooseNextMove(board: BoardState): BotMove {
        if (!board.isGameScreen) return BotMove.Wait("Chưa thấy màn hình game Solitaire")
        if (board.foundations.all { it != null && it.rank == 13 }) return BotMove.GameWon

        observe(board)

        val plan = search(board)
        if (plan != null) {
            val fromWaste = plan.kind == Kind.WASTE_TO_FOUNDATION || plan.kind == Kind.WASTE_TO_TABLEAU
            // The planned card is deeper in the stock: keep drawing until it shows up
            if (!fromWaste || board.wasteCard?.let(::id) == plan.card) return play(board, plan)
        }
        return draw(board, wanted = plan?.card)
    }

    private fun observe(board: BoardState) {
        val hidden = board.columns.sumOf { it.hiddenCount }
        val found = board.foundations.sumOf { it?.rank ?: 0 }
        val out = hidden + found + board.columns.sumOf { it.cards.size }
        if (minHidden != Int.MAX_VALUE && hidden > minHidden + 2) reset() // a new deal

        val sig = board.stateSignature()
        if (sig == lastBoardSig) {
            if (lastMoveSig == STOCK) {
                stockFails++
            } else if (lastMoveSig.isNotEmpty() && ++attempt >= MAX_ATTEMPTS) {
                banned += lastMoveSig
                attempt = 0
            }
        } else {
            if (lastMoveSig.contains("->F") && found <= lastFoundationSum) tapUnreliable = true
            attempt = 0
            stockFails = 0
        }
        lastBoardSig = sig
        lastFoundationSum = found

        if (hidden < minHidden || out > maxOut || found > maxFound) onProgress()
        minHidden = minOf(minHidden, hidden)
        maxOut = maxOf(maxOut, out)
        maxFound = maxOf(maxFound, found)

        val inPlay = board.columns.flatMap { c -> c.cards.map(::id) }.toSet()
        knownStock.removeAll { it in inPlay || rank(it) <= board.foundationRankFor(Suit.entries[suit(it)]) }
        val top = board.wasteCard?.let(::id) ?: -1
        if (top >= 0) {
            knownStock += top
            // Meeting a card again after drawing others means the whole stock went round
            if (top != lastWasteTop && !seenThisCycle.add(top) && !cycleDone) {
                cycleDone = true
                // With three-card draws some cards seen earlier can no longer surface
                knownStock.retainAll(seenThisCycle)
            }
        }
        lastWasteTop = top
        visited += tableauKey(board.columns.map { c -> c.cards.map(::id).toIntArray() }.toTypedArray())
    }

    // ---- search ------------------------------------------------------------------------------

    private fun search(board: BoardState): Move? {
        val hidden = IntArray(7) { board.columns[it].hiddenCount }
        val open = hidden.all { it == 0 }
        val root = Node(
            Array(7) { i -> board.columns[i].cards.map(::id).toIntArray() },
            IntArray(4) { board.foundationRankFor(Suit.entries[it]) },
            knownStock.toSet(), null, 0, 0f
        )
        val top = board.wasteCard?.let(::id) ?: -1

        val queue = ArrayDeque<Node>()
        val seen = HashSet<String>()
        queue += root
        seen += key(root)
        var best: Node? = null
        var expanded = 0

        while (queue.isNotEmpty() && expanded < MAX_NODES) {
            val node = queue.removeFirst()
            expanded++
            for (m in moves(node, hidden)) {
                if (node.first == null && signature(m) in banned) continue
                var value = node.value - 0.5f
                val cols = node.cols.copyOf()
                val found = node.found.copyOf()
                var waste = node.waste
                val s = suit(m.card)
                when (m.kind) {
                    Kind.TABLEAU_TO_FOUNDATION -> {
                        cols[m.src] = cols[m.src].copyOf(cols[m.src].size - 1)
                        value += foundationGain(m.card, node.found, open)
                        found[s]++
                    }
                    Kind.WASTE_TO_FOUNDATION -> {
                        waste = waste - m.card
                        value += foundationGain(m.card, node.found, open) + 3f
                        found[s]++
                    }
                    Kind.WASTE_TO_TABLEAU -> {
                        waste = waste - m.card
                        cols[m.dst] = cols[m.dst] + m.card
                        // Parking a stock card on the tableau is no gain by itself; it is once we are stalled
                        value += if (cycleDone) 5f else 0f
                    }
                    Kind.FOUNDATION_TO_TABLEAU -> {
                        found[s]--
                        cols[m.dst] = cols[m.dst] + m.card
                        value -= 13f
                    }
                    Kind.TABLEAU -> {
                        val at = cols[m.src].indexOf(m.card)
                        cols[m.dst] = cols[m.dst] + cols[m.src].copyOfRange(at, cols[m.src].size)
                        cols[m.src] = cols[m.src].copyOf(at)
                        value -= 0.5f
                    }
                }
                if ((m.kind == Kind.WASTE_TO_FOUNDATION || m.kind == Kind.WASTE_TO_TABLEAU) && m.card != top) value -= 1f

                // Never step back into a position already tried since the last real progress
                if (node.first == null && m.kind == Kind.TABLEAU && tableauKey(cols) in visited) continue

                val reveals = (m.kind == Kind.TABLEAU || m.kind == Kind.TABLEAU_TO_FOUNDATION) &&
                    cols[m.src].isEmpty() && hidden[m.src] > 0
                if (reveals) value += 40f + 2f * hidden[m.src]

                val next = Node(cols, found, waste, node.first ?: m, node.depth + 1, value)
                if (!seen.add(key(next))) continue
                if (value > (best?.value ?: 0f)) best = next
                // What lies under a revealed card is unknown, so plans end there
                if (!reveals && next.depth < MAX_DEPTH) queue += next
            }
        }
        return best?.first
    }

    private fun foundationGain(card: Int, found: IntArray, open: Boolean): Float {
        val r = rank(card)
        val opposite = if (Suit.entries[suit(card)].isRed) BLACK else RED
        val safe = r <= 2 || opposite.minOf { found[it] } >= r - 1
        return if (safe || open) 10f else if (cycleDone) 3f else -1f
    }

    private fun moves(n: Node, hidden: IntArray): List<Move> {
        val out = ArrayList<Move>()
        for (i in 0 until 7) {
            val c = n.cols[i]
            if (c.isNotEmpty() && n.found[suit(c.last())] == rank(c.last()) - 1) {
                out += Move(Kind.TABLEAU_TO_FOUNDATION, i, suit(c.last()), c.last())
            }
        }
        for (w in n.waste) if (n.found[suit(w)] == rank(w) - 1) out += Move(Kind.WASTE_TO_FOUNDATION, -1, suit(w), w)

        var emptyUsed = false
        for (dst in 0 until 7) {
            val target = n.cols[dst].lastOrNull()
            if (target == null) {
                if (hidden[dst] > 0 || emptyUsed) continue // empty columns are interchangeable
                emptyUsed = true
            }
            for (src in 0 until 7) {
                if (src == dst) continue
                val c = n.cols[src]
                for (k in c.indices) {
                    if (!fits(c[k], target)) continue
                    if (target == null && k == 0 && hidden[src] == 0) continue
                    out += Move(Kind.TABLEAU, src, dst, c[k])
                }
            }
            for (w in n.waste) if (fits(w, target)) out += Move(Kind.WASTE_TO_TABLEAU, -1, dst, w)
            if (target != null) for (s in 0 until 4) {
                if (n.found[s] > 2 && fits(s * 13 + n.found[s] - 1, target)) {
                    out += Move(Kind.FOUNDATION_TO_TABLEAU, s, dst, s * 13 + n.found[s] - 1)
                }
            }
        }
        return out
    }

    private fun fits(card: Int, target: Int?): Boolean =
        if (target == null) rank(card) == 13
        else rank(card) == rank(target) - 1 && Suit.entries[suit(card)].isRed != Suit.entries[suit(target)].isRed

    private fun tableauKey(cols: Array<IntArray>) = buildString {
        for (c in cols) { for (x in c) append('0' + x); append('|') }
    }

    private fun key(n: Node) = buildString {
        append(tableauKey(n.cols))
        for (f in n.found) append('0' + f)
        for (w in n.waste.sorted()) append('0' + w)
    }

    // ---- output ------------------------------------------------------------------------------

    private fun play(board: BoardState, m: Move): BotMove {
        val sig = signature(m)
        if (sig != lastMoveSig) attempt = 0
        lastMoveSig = sig
        val name = label(m.card)

        val srcRect: PileRect
        val card: DetectedCard?
        when (m.kind) {
            Kind.TABLEAU, Kind.TABLEAU_TO_FOUNDATION -> {
                card = board.columns[m.src].cards.first { id(it) == m.card }
                srcRect = board.columns[m.src].emptyRect
            }
            Kind.WASTE_TO_FOUNDATION, Kind.WASTE_TO_TABLEAU -> {
                card = board.wasteCard
                srcRect = board.wasteRect
            }
            Kind.FOUNDATION_TO_TABLEAU -> {
                val f = board.findFoundationIndex(Suit.entries[m.src])
                card = board.foundations[f]
                srcRect = board.foundationRects[f]
            }
        }
        val startX = card?.centerX ?: srcRect.centerX
        val startY = card?.centerY ?: srcRect.centerY
        val grab = startY - (card?.topY ?: srcRect.top)

        if (m.kind == Kind.TABLEAU_TO_FOUNDATION || m.kind == Kind.WASTE_TO_FOUNDATION) {
            val f = board.findFoundationIndex(Suit.entries[m.dst])
            val r = board.foundationRects[f]
            return BotMove.Drag(
                startX, startY, r.centerX, r.top + grab, "$name → Foundation ${f + 1}", sig,
                preferTap = !tapUnreliable && attempt % 2 == 0, attempt = attempt
            )
        }
        val dst = board.columns[m.dst]
        val target = dst.topCard
        // Line the dragged card up with the place where it will lie
        val endY = (target?.let { it.topY + dst.emptyRect.width * 0.25f } ?: dst.emptyRect.top) + grab
        val where = target?.let { "${it.shortLabel()} (C${m.dst + 1})" } ?: "Trống (C${m.dst + 1})"
        return BotMove.Drag(startX, startY, dst.emptyRect.centerX, endY, "$name → $where", sig, attempt = attempt)
    }

    private fun draw(board: BoardState, wanted: Int?): BotMove {
        if (!board.hasStock && board.wasteCard == null) return BotMove.Stuck("Không còn nước đi hợp lệ")
        if (stockFails >= 6) return BotMove.Stuck("Bấm rút bài nhưng game không phản hồi")
        if ((cycleDone && wanted == null) || drawsSinceProgress >= MAX_DRAWS) {
            return BotMove.Stuck("Đã xoay hết bộ bài mà không còn nước đi")
        }
        drawsSinceProgress++
        lastMoveSig = STOCK
        val why = wanted?.let { "tìm ${label(it)}" } ?: "$drawsSinceProgress"
        return BotMove.Tap(board.stockRect.centerX, board.stockRect.centerY, "Rút bài ($why)", STOCK)
    }

    private fun signature(m: Move): String = when (m.kind) {
        Kind.TABLEAU_TO_FOUNDATION -> "T${m.src}->F${m.dst}:${label(m.card)}"
        Kind.WASTE_TO_FOUNDATION -> "W->F${m.dst}:${label(m.card)}"
        Kind.TABLEAU -> "T${m.src}->T${m.dst}:${label(m.card)}"
        Kind.WASTE_TO_TABLEAU -> "W->T${m.dst}:${label(m.card)}"
        Kind.FOUNDATION_TO_TABLEAU -> "F${m.src}->T${m.dst}:${label(m.card)}"
    }

    private fun id(c: DetectedCard) = c.suit.ordinal * 13 + c.rank - 1
    private fun suit(card: Int) = card / 13
    private fun rank(card: Int) = card % 13 + 1
    private fun label(card: Int) = DetectedCard(rank(card), Suit.entries[suit(card)], 0f, 0f, 0f, 0f).shortLabel()

    private companion object {
        const val STOCK = "STOCK"
        const val MAX_ATTEMPTS = 4
        const val MAX_DRAWS = 80
        const val MAX_DEPTH = 6
        const val MAX_NODES = 500
        val RED = Suit.entries.filter { it.isRed }.map { it.ordinal }
        val BLACK = Suit.entries.filter { !it.isRed }.map { it.ordinal }
    }
}
