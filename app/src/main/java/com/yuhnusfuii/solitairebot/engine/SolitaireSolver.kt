package com.yuhnusfuii.solitairebot.engine

import com.yuhnusfuii.solitairebot.engine.KlondikeTable.Companion.NONE
import com.yuhnusfuii.solitairebot.engine.KlondikeTable.Companion.fits
import com.yuhnusfuii.solitairebot.model.BoardState
import com.yuhnusfuii.solitairebot.model.BotMove
import com.yuhnusfuii.solitairebot.model.DetectedCard
import com.yuhnusfuii.solitairebot.model.Suit
import java.util.stream.IntStream
import kotlin.random.Random

/**
 * Klondike player for one- and three-card draws.
 *
 * It remembers the exact order of the stock pile, and judges every possible move by dealing the
 * still unknown cards at random many times and playing each of those games to the end.
 *
 * A move only counts as played once the board really changed; otherwise it is retried and finally
 * banned, so a missed touch neither loses a good move nor repeats forever.
 */
class SolitaireSolver(private val samples: Int = 1000, private val seed: Int = 1) {

    private enum class Kind { TABLEAU, TABLEAU_TO_FOUNDATION, DECK_TO_TABLEAU, DECK_TO_FOUNDATION, FOUNDATION_TO_TABLEAU, DRAW }

    /** [src] is a column, a deck index or a suit; [at] the index of the card inside column [src]. */
    private class Move(val kind: Kind, val card: Int, val src: Int, val dst: Int, val at: Int = 0)

    private val table = KlondikeTable()
    private var drawKnown = false
    private var deckSynced = false

    private var lastBoard: BoardState? = null
    private var lastSig = ""
    private var attempt = 0
    private var stockFails = 0
    private val banned = HashSet<String>()
    private val visited = HashSet<String>()
    private var pendingCard = -1
    /** Signatures of moves already decided on. */
    private val plan = ArrayDeque<String>()
    private var idleMoves = 0
    private var rescues = MAX_RESCUES
    private var progress = Int.MIN_VALUE
    /** The table as it should look once the last move has gone through. */
    private val next = KlondikeTable()
    private var hasNext = false
    private var interrupted = false

    fun reset() {
        table.n = 0
        table.p = 0
        deckSynced = false
        lastBoard = null
        lastSig = ""
        attempt = 0
        stockFails = 0
        banned.clear()
        visited.clear()
        pendingCard = -1
        plan.clear()
        idleMoves = 0
        rescues = MAX_RESCUES
        progress = Int.MIN_VALUE
        hasNext = false
        interrupted = false
    }

    /**
     * Whether [board] is exactly what the last move had to lead to, so that there is no need to look
     * twice. Never true while the move uncovers a card not seen before.
     */
    fun isExpected(board: BoardState): Boolean {
        if (!hasNext || !board.isGameScreen || board.unreadable) return false
        val t = next
        val top = if (t.p > 0) t.deck[t.p - 1] else NONE
        if (top != (board.wasteCard?.let(::id) ?: NONE) || board.hasStock != t.p < t.n) return false
        if (Suit.entries.any { t.found[it.ordinal] != board.foundationRankFor(it) }) return false
        return board.columns.withIndex().all { (i, c) ->
            c.hiddenCount == t.hid[i] && c.hiddenCount + c.cards.size == t.len[i] &&
                c.cards.withIndex().all { (k, card) -> t.col[i][t.hid[i] + k] == id(card) }
        }
    }

    /** An ad or a popup swallowed the last touch, so a missing reaction is not the move's fault. */
    fun onInterrupted() {
        interrupted = true
    }

    fun chooseNextMove(board: BoardState): BotMove {
        if (!board.isGameScreen) return BotMove.Wait("Chưa thấy màn hình game Solitaire")
        if (board.foundations.all { it != null && it.rank == 13 }) return BotMove.GameWon

        hasNext = false
        observe(board)
        if (stockFails >= 6) return BotMove.Stuck("Bấm rút bài nhưng game không phản hồi")

        // Aces and twos are never needed on the tableau, and one lying ready is not worth walking past
        movesOf(table).firstOrNull {
            it.card >= 0 && it.card % 13 <= 1 && signature(it) !in banned &&
                (it.kind == Kind.TABLEAU_TO_FOUNDATION || (it.kind == Kind.DECK_TO_FOUNDATION && it.src == table.p - 1))
        }?.let { return play(board, it) }

        // On the way to a stock card chosen earlier: nothing new to think about until it shows up
        val top = if (table.p > 0) table.deck[table.p - 1] else -1
        if (pendingCard >= 0 && pendingCard != top && reachableNow(pendingCard)) return draw(board, pendingCard)
        pendingCard = -1

        if (plan.isNotEmpty()) {
            val next = movesOf(table).firstOrNull { signature(it) == plan.first() && plan.first() !in banned }
            if (next != null) return carryOut(board, next)
            plan.clear()
        }

        var moves = candidates()
        if (moves.isEmpty()) {
            plan.addAll(wayOut())
            movesOf(table).firstOrNull { signature(it) == plan.firstOrNull() }?.let { return carryOut(board, it) }
            plan.clear()
        }
        if (moves.isEmpty() && banned.isNotEmpty() && rescues-- > 0) {
            // Rather try a move again that failed before than give up
            banned.clear()
            moves = candidates()
        }
        val best = pick(moves)
            ?: return BotMove.Stuck("Ván này bí rồi: đã thử hết mọi cách xếp mà không còn nước nào")
        if (best.kind != Kind.DRAW && ++idleMoves > MAX_IDLE) {
            return BotMove.Stuck("Đi loanh quanh mãi không tiến triển, ván này có lẽ bí rồi")
        }
        return carryOut(board, best)
    }

    private fun carryOut(board: BoardState, best: Move): BotMove {
        if (best.kind == Kind.DRAW) return draw(board, -1)
        if ((best.kind == Kind.DECK_TO_TABLEAU || best.kind == Kind.DECK_TO_FOUNDATION) && best.src != table.p - 1) {
            pendingCard = best.card
            return draw(board, best.card)
        }
        return play(board, best)
    }

    // ---- what is known -----------------------------------------------------------------------

    private fun observe(board: BoardState) {
        val previous = lastBoard
        val changed = previous == null || previous.stateSignature() != board.stateSignature()
        val excused = interrupted
        interrupted = false
        if (!changed) {
            if (excused) {
                // Same position as before the interruption: simply do it again
            } else if (lastSig == STOCK) {
                stockFails++
            } else if (lastSig.isNotEmpty() && ++attempt >= MAX_ATTEMPTS) {
                banned += lastSig
                attempt = 0
            }
        } else {
            attempt = 0
            stockFails = 0
            if (lastSig == plan.firstOrNull()) plan.removeFirst()
        }
        val inPlay = board.columns.sumOf { it.hiddenCount + it.cards.size } + board.foundations.sumOf { it?.rank ?: 0 }
        val size = (52 - inPlay).coerceIn(0, 24)
        val hidden = board.columns.sumOf { it.hiddenCount }
        if (previous != null && hidden > previous.columns.sumOf { it.hiddenCount } + 2) reset() // a new deal

        val t = table
        for (i in 0 until 7) {
            val c = board.columns[i]
            t.hid[i] = c.hiddenCount
            t.len[i] = c.hiddenCount + c.cards.size
            for (k in 0 until c.hiddenCount) t.col[i][k] = -1
            c.cards.forEachIndexed { k, card -> t.col[i][c.hiddenCount + k] = id(card) }
        }
        for (s in 0 until 4) t.found[s] = board.foundationRankFor(Suit.entries[s])
        if (changed) trackDeck(board, previous, size)
        lastBoard = board

        val now = t.found.sum() * 100 - hidden * 100 - size
        if (now > progress) {
            progress = now
            idleMoves = 0
            banned.clear()
        }
        if (changed) visited += key(t)
    }

    /** Follows the stock pile: every card seen once is known by its position from then on. */
    private fun trackDeck(board: BoardState, previous: BoardState?, size: Int) {
        val t = table
        val top = board.wasteCard?.let(::id) ?: -1
        var p = t.p
        if (previous != null && size == t.n) {
            val moved = top != (previous.wasteCard?.let(::id) ?: -1) ||
                board.hasStock != previous.hasStock
            if (lastSig == STOCK && moved) {
                if (deckSynced && p == 0 && size > 3 && board.wasteFan > 0) {
                    t.drawCount = if (board.wasteFan == 1) 1 else 3
                    drawKnown = true
                }
                p = t.drawn(p)
            }
        } else if (previous != null && size == t.n - 1 && p > 0) {
            t.takeDeck(p - 1)
            p = t.p
        } else {
            forget(size)
        }

        // The pile itself tells where we are at both ends
        val actual = when {
            top < 0 -> 0
            !board.hasStock -> size
            else -> p.coerceIn(1, maxOf(1, size - 1))
        }
        if (actual != p) {
            forget(size)
            deckSynced = false
        }
        if (top < 0 || !board.hasStock) deckSynced = true
        t.p = actual
        if (actual > 0) {
            if (t.deck[actual - 1] >= 0 && t.deck[actual - 1] != top) {
                forget(size)
                deckSynced = top < 0 || !board.hasStock
            }
            t.deck[actual - 1] = top
        }
        // A card lying in the open cannot be in the pile as well
        for (i in 0 until t.n) if (t.deck[i] >= 0 && i != actual - 1 && isOpen(t.deck[i], top)) t.deck[i] = -1
    }

    private fun forget(size: Int) {
        table.n = size
        table.deck.fill(-1)
    }

    private fun isOpen(card: Int, wasteTop: Int): Boolean {
        val t = table
        if (card == wasteTop || t.found[card / 13] > card % 13) return true
        for (i in 0 until 7) for (k in t.hid[i] until t.len[i]) if (t.col[i][k] == card) return true
        return false
    }

    private fun reachableNow(card: Int): Boolean {
        var hit = false
        table.reachable { i ->
            hit = table.deck[i] == card
            hit
        }
        return hit
    }

    // ---- choosing ----------------------------------------------------------------------------

    private fun candidates(): List<Move> {
        val t = table
        val scratch = KlondikeTable()
        return movesOf(t).filter { m ->
            if (m.kind == Kind.DRAW) return@filter true
            if (signature(m) in banned) return@filter false
            scratch.copyFrom(t)
            apply(scratch, m)
            key(scratch) !in visited
        }
    }

    /**
     * Nothing new is one move away. Before giving up, look through every rearrangement of the open
     * cards for one that finally uncovers a card or uses one from the stock.
     */
    private fun wayOut(): List<String> {
        class Node(val t: KlondikeTable, val path: List<String>)
        val queue = ArrayDeque<Node>()
        val seen = hashSetOf(key(table))
        queue += Node(KlondikeTable().also { it.copyFrom(table) }, emptyList())
        while (queue.isNotEmpty() && seen.size < MAX_POSITIONS) {
            val node = queue.removeFirst()
            for (m in movesOf(node.t)) {
                val sig = signature(m)
                if (m.kind == Kind.DRAW || sig in banned) continue
                val next = KlondikeTable()
                next.copyFrom(node.t)
                apply(next, m)
                val path = node.path + sig
                if (next.n < node.t.n || next.hid.sum() < node.t.hid.sum()) return path
                if (seen.add(key(next))) queue += Node(next, path)
            }
        }
        return emptyList()
    }

    private fun movesOf(t: KlondikeTable): List<Move> {
        val out = ArrayList<Move>()
        for (i in 0 until 7) if (t.len[i] > 0 && t.toFoundation(t.top(i))) {
            out += Move(Kind.TABLEAU_TO_FOUNDATION, t.top(i), i, t.top(i) / 13)
        }
        for (s in 0 until 7) for (k in t.hid[s] until t.len[s]) {
            var emptyTried = false
            for (d in 0 until 7) {
                if (d == s || !fits(t.col[s][k], t.top(d))) continue
                if (t.top(d) == NONE) {
                    if (emptyTried || (k == 0 && t.hid[s] == 0)) continue
                    emptyTried = true
                }
                out += Move(Kind.TABLEAU, t.col[s][k], s, d, k)
            }
        }
        var unknown = false
        val tried = HashSet<Int>()
        t.reachable { i ->
            val c = t.deck[i]
            if (c < 0) {
                unknown = true
            } else if (tried.add(i)) {
                if (t.toFoundation(c)) out += Move(Kind.DECK_TO_FOUNDATION, c, i, c / 13)
                var emptyTried = false
                for (d in 0 until 7) if (fits(c, t.top(d))) {
                    if (t.top(d) == NONE) {
                        if (emptyTried) continue
                        emptyTried = true
                    }
                    out += Move(Kind.DECK_TO_TABLEAU, c, i, d)
                }
            }
            false
        }
        for (s in 0 until 4) if (t.found[s] > 2) {
            val c = s * 13 + t.found[s] - 1
            for (d in 0 until 7) if (t.top(d) != NONE && fits(c, t.top(d))) out += Move(Kind.FOUNDATION_TO_TABLEAU, c, s, d)
        }
        if (unknown) out += Move(Kind.DRAW, -1, 0, 0)
        return out
    }

    private fun pick(moves: List<Move>): Move? {
        if (moves.size <= 1) return moves.firstOrNull()

        val unseen = (0 until 52).filter { c -> !isOpen(c, -1) && (0 until table.n).none { table.deck[it] == c } }.toIntArray()
        var field = moves.indices.toList()
        // Tie-breaker against pointless shuffling
        val bias = FloatArray(moves.size) { i ->
            val m = moves[i]
            val quiet = m.kind == Kind.TABLEAU && !(m.at == table.hid[m.src] && m.at > 0)
            (if (quiet || m.kind == Kind.FOUNDATION_TO_TABLEAU) -0.01f else 0f) - drawCost(m)
        }
        val total = FloatArray(moves.size)
        var done = 0
        // Spend most of the simulated games on the moves that look best
        for ((share, keep) in listOf(0.25f to 4, 0.35f to 2, 0.4f to 1)) {
            val count = maxOf(4, (samples * share * (if (field.size <= 4) 2 else 1)).toInt())
            val from = done
            val round = IntStream.range(from, from + count).parallel().mapToObj { s -> sample(moves, field, unseen, s) }.toList0()
            for (r in round) for (k in field.indices) total[field[k]] += r[k]
            done += count
            field = field.sortedByDescending { total[it] / done + bias[it] }.take(keep)
            if (field.size == 1) break
        }
        return moves[field[0]]
    }

    /** Drawing takes time, and going through the pile again costs points: only do it for a real gain. */
    private fun drawCost(m: Move): Float {
        if (m.kind != Kind.DRAW && m.kind != Kind.DECK_TO_TABLEAU && m.kind != Kind.DECK_TO_FOUNDATION) return 0f
        var at = table.p
        var cost = 0f
        do {
            if (m.kind != Kind.DRAW && at - 1 == m.src) break
            cost += if (at >= table.n) RECYCLE_COST else DRAW_COST
            at = table.drawn(at)
        } while (m.kind != Kind.DRAW && at != table.p)
        return cost
    }

    private fun <T> java.util.stream.Stream<T>.toList0(): List<T> = collect(java.util.stream.Collectors.toList())

    private fun sample(moves: List<Move>, field: List<Int>, unseen: IntArray, s: Int): FloatArray {
        val cards = unseen.copyOf()
        cards.shuffle(Random(seed * 1_000_003 + s))
        val world = KlondikeTable()
        world.copyFrom(table)
        var u = 0
        for (i in 0 until 7) for (k in 0 until world.hid[i]) world.col[i][k] = cards.getOrElse(u++) { 0 }
        for (i in 0 until world.n) if (world.deck[i] < 0) world.deck[i] = cards.getOrElse(u++) { 0 }
        val play = KlondikeTable()
        return FloatArray(field.size) { k ->
            play.copyFrom(world)
            apply(play, moves[field[k]])
            play.playOut()
        }
    }

    private fun apply(t: KlondikeTable, m: Move) {
        when (m.kind) {
            Kind.TABLEAU -> t.moveRun(m.src, m.at, m.dst)
            Kind.TABLEAU_TO_FOUNDATION -> t.popToFoundation(m.src)
            Kind.DECK_TO_TABLEAU -> t.put(m.dst, t.takeDeck(m.src))
            Kind.DECK_TO_FOUNDATION -> t.found[t.takeDeck(m.src) / 13]++
            Kind.FOUNDATION_TO_TABLEAU -> {
                t.found[m.src]--
                t.put(m.dst, m.card)
            }
            Kind.DRAW -> t.p = t.drawn(t.p)
        }
    }

    /** Which cards lie open where; two layouts that only swap columns count as the same. */
    private fun key(t: KlondikeTable): String {
        val cols = (0 until 7).map { i ->
            buildString {
                append('0' + t.hid[i])
                for (k in t.hid[i] until t.len[i]) append('A' + t.col[i][k])
            }
        }.sorted()
        return cols.joinToString("|") + t.found.joinToString(",") + "/" + t.n
    }

    // ---- output ------------------------------------------------------------------------------

    private fun play(board: BoardState, m: Move): BotMove {
        val sig = signature(m)
        if (sig != lastSig) attempt = 0
        lastSig = sig
        val name = label(m.card)
        next.copyFrom(table)
        apply(next, m)
        hasNext = true

        val card: DetectedCard = when (m.kind) {
            Kind.TABLEAU, Kind.TABLEAU_TO_FOUNDATION -> board.columns[m.src].cards.first { id(it) == m.card }
            Kind.FOUNDATION_TO_TABLEAU -> board.foundations.first { it != null && id(it) == m.card }!!
            else -> board.wasteCard!!
        }
        val grab = card.centerY - card.topY
        val alternate = attempt % 2 == 1

        if (m.kind == Kind.TABLEAU_TO_FOUNDATION || m.kind == Kind.DECK_TO_FOUNDATION) {
            val f = board.findFoundationIndex(Suit.entries[m.dst])
            val r = board.foundationRects[f]
            return BotMove.Drag(
                card.centerX, card.centerY, r.centerX, r.top + grab, "$name → Foundation ${f + 1}", sig,
                preferTap = !alternate, attempt = attempt
            )
        }
        // A tapped card flies to its foundation if it can, else to a column that accepts it. So a tap
        // does what we want only when our target is the one place (or one of several empty columns).
        val table = table
        val spots = (0 until 7).filter { it != m.src || m.kind != Kind.TABLEAU }.map { table.top(it) }.filter { fits(m.card, it) }
        val lastOfColumn = m.kind != Kind.TABLEAU || m.at == table.len[m.src] - 1
        val tapWorks = m.kind != Kind.FOUNDATION_TO_TABLEAU && spots.distinct().size == 1 &&
            !(lastOfColumn && table.toFoundation(m.card))

        val dst = board.columns[m.dst]
        val target = dst.topCard
        val endY = (target?.let { it.topY + dst.emptyRect.width * 0.25f } ?: dst.emptyRect.top) + grab
        val where = target?.let { "${it.shortLabel()} (C${m.dst + 1})" } ?: "Trống (C${m.dst + 1})"
        return BotMove.Drag(
            card.centerX, card.centerY, dst.emptyRect.centerX, endY, "$name → $where", sig,
            preferTap = tapWorks && !alternate, attempt = attempt
        )
    }

    private fun draw(board: BoardState, wanted: Int): BotMove {
        lastSig = STOCK
        next.copyFrom(table)
        next.p = next.drawn(next.p)
        hasNext = true
        val why = if (wanted >= 0) "Rút bài (tìm ${label(wanted)})" else "Rút bài"
        return BotMove.Tap(board.stockRect.centerX, board.stockRect.centerY, why, STOCK)
    }

    private fun signature(m: Move): String = when (m.kind) {
        Kind.TABLEAU_TO_FOUNDATION -> "T${m.src}->F${m.dst}:${label(m.card)}"
        Kind.DECK_TO_FOUNDATION -> "W->F${m.dst}:${label(m.card)}"
        Kind.TABLEAU -> "T${m.src}->T${m.dst}:${label(m.card)}"
        Kind.DECK_TO_TABLEAU -> "W->T${m.dst}:${label(m.card)}"
        Kind.FOUNDATION_TO_TABLEAU -> "F${m.src}->T${m.dst}:${label(m.card)}"
        Kind.DRAW -> STOCK
    }

    private fun id(c: DetectedCard) = c.suit.ordinal * 13 + c.rank - 1
    private fun label(card: Int) = DetectedCard(card % 13 + 1, Suit.entries[card / 13], 0f, 0f, 0f, 0f).shortLabel()

    private companion object {
        const val STOCK = "STOCK"
        const val MAX_ATTEMPTS = 4
        const val MAX_IDLE = 60
        const val MAX_POSITIONS = 5000
        const val MAX_RESCUES = 3
        // As shares of a won game; higher values save more draws but lose games
        const val DRAW_COST = 0.0007f
        const val RECYCLE_COST = 0.004f
    }
}
