package com.yuhnusfuii.solitairebot.engine

import com.yuhnusfuii.solitairebot.engine.KlondikeTable.Companion.NONE
import com.yuhnusfuii.solitairebot.engine.KlondikeTable.Companion.fits
import com.yuhnusfuii.solitairebot.model.BoardState
import com.yuhnusfuii.solitairebot.model.BotMove
import com.yuhnusfuii.solitairebot.model.DetectedCard
import com.yuhnusfuii.solitairebot.model.Suit
import com.yuhnusfuii.solitairebot.model.TableauColumn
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
class SolitaireSolver(private val samples: Int = 1000, private val seed: Int = 1, private val book: DealBook = DealBook()) {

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

    /** The table right before the last played move, for taking that move back. */
    private val before = KlondikeTable()
    private var lastMove: Move? = null
    /** Everything known about this level, from earlier games too. */
    private var deal = Deal()
    /** Whether [deal] also covers the stock; not for a game joined halfway. */
    private var knowsStock = false
    private var searched = ""
    private var pendingDraws = 0
    /** Draws that showed another card than noted, and draws since the last progress. */
    private var surprises = 0
    private var idleDraws = 0
    private var learned = false

    /** The complete way to win is known; from here on nothing is left to chance. */
    var solved = false
        private set
    val attemptNumber: Int get() = deal.plays
    /** Playing this level again makes sense: the last game showed new cards, or there was only one so far. */
    val worthReplaying: Boolean get() = knowsStock && (learned || deal.plays < 3)
    /** Cleared for good when the game does not react to its undo button. */
    private var canUndo = true
    private var value = FloatArray(0)
    /** How many of the simulated games the last picked move won. */
    private var winShare = 1f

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
        lastMove = null
        deal = Deal()
        knowsStock = false
        searched = ""
        solved = false
        learned = false
        surprises = 0
        idleDraws = 0
    }

    /**
     * Whether [board] is exactly what the last move had to lead to, so that there is no need to look
     * twice. A card not seen before can only be accepted as such with [allowNew].
     */
    fun isExpected(board: BoardState, allowNew: Boolean = false): Boolean {
        if (!hasNext || !board.isGameScreen || board.unreadable) return false
        val t = next
        val open = board.columns.flatMap { it.cards }.map(::id)
        fun fits(expected: Int, seen: Int) = expected == seen ||
            allowNew && expected == -1 && seen >= 0 && t.found[seen / 13] <= seen % 13 && open.count { it == seen } <= 1 &&
            (0 until 7).none { i -> (0 until t.len[i]).any { t.col[i][it] == seen } }
        val top = if (t.p > 0) t.deck[t.p - 1] else NONE
        if (!fits(top, board.wasteCard?.let(::id) ?: NONE) || board.hasStock != t.p < t.n) return false
        if (Suit.entries.any { t.found[it.ordinal] != board.foundationRankFor(it) }) return false
        return board.columns.withIndex().all { (i, c) ->
            c.hiddenCount == t.hid[i] && c.hiddenCount + c.cards.size == t.len[i] &&
                c.cards.withIndex().all { (k, card) -> fits(t.col[i][t.hid[i] + k], id(card)) }
        }
    }

    /**
     * [board] as it certainly is after the last move, or null if that cannot be told from this read.
     * Score popups hide the card just moved for almost a second. Once the card has left its old place
     * and every readable pile is as it should be, what lies underneath is known anyway.
     *
     * @param allowNew also when the move uncovers a new card; then two reads should agree on it
     */
    fun complete(board: BoardState, allowNew: Boolean = false): BoardState? {
        if (isExpected(board, allowNew)) return board
        val m = lastMove ?: return null
        val old = lastBoard ?: return null
        if (!hasNext || !board.isGameScreen || lastSig != signature(m) || board.doubtful.isEmpty() || board.doubtful.size > 2) return null
        val source = when (m.kind) {
            Kind.TABLEAU, Kind.TABLEAU_TO_FOUNDATION -> BoardState.COLUMN + m.src
            Kind.DECK_TO_TABLEAU, Kind.DECK_TO_FOUNDATION -> BoardState.WASTE
            else -> return null
        }
        if (BoardState.WASTE in board.doubtful) return null
        val toFoundation = m.kind == Kind.TABLEAU_TO_FOUNDATION || m.kind == Kind.DECK_TO_FOUNDATION
        val moved = if (source == BoardState.WASTE) listOfNotNull(old.wasteCard) else old.columns[m.src].cards.dropWhile { id(it) != m.card }
        val slot = old.findFoundationIndex(Suit.entries[m.card / 13])
        // With the old place covered as well, only the card's arrival proves that it moved
        val left = if (source !in board.doubtful) null else {
            if ((if (toFoundation) slot else BoardState.COLUMN + m.dst) in board.doubtful) return null
            old.columns[m.src].without(moved, next.col[m.src].getOrElse(next.len[m.src] - 1) { NONE }) ?: return null
        }
        val full = board.copy(
            foundations = board.foundations.mapIndexed { i, card ->
                if (i !in board.doubtful) card else if (toFoundation && i == slot) moved.firstOrNull()?.movedTo(old.foundationRects[i].centerX, old.foundationRects[i].top) else old.foundations[i]
            },
            columns = board.columns.mapIndexed { i, column ->
                if (BoardState.COLUMN + i !in board.doubtful) column else if (left != null && i == m.src) left else if (!toFoundation && i == m.dst) old.columns[i].with(moved) else old.columns[i]
            },
            unreadable = false, doubtful = emptySet()
        )
        return full.takeIf { isExpected(it, allowNew) }
    }

    private fun DetectedCard.movedTo(x: Float, y: Float) = copy(centerX = x, centerY = centerY - topY + y, topY = y, bottomY = bottomY - topY + y)

    /** What stays behind when [gone] leaves; [below] is the card it uncovers. Null if that one is not known yet. */
    private fun TableauColumn.without(gone: List<DetectedCard>, below: Int): TableauColumn? {
        val width = emptyRect.width
        fun DetectedCard.onTop() = copy(centerY = topY + width * 0.76f, bottomY = topY + width * 1.53f)
        val rest = cards.dropLast(gone.size)
        if (rest.isNotEmpty()) return copy(cards = rest.dropLast(1) + rest.last().onTop())
        if (hiddenCount == 0) return copy(cards = emptyList())
        if (below < 0) return null
        val first = cards.firstOrNull() ?: return null
        val y = first.topY - (first.topY - emptyRect.top) / hiddenCount
        return copy(hiddenCount = hiddenCount - 1, cards = listOf(first.copy(rank = below % 13 + 1, suit = Suit.entries[below / 13], topY = y).onTop()))
    }

    private fun TableauColumn.with(more: List<DetectedCard>): TableauColumn {
        val width = emptyRect.width
        val pitch = if (cards.size > 1) cards[cards.size - 1].topY - cards[cards.size - 2].topY else width * 0.46f
        val first = cards.lastOrNull()?.let { it.topY + pitch } ?: emptyRect.top
        val all = cards + more.mapIndexed { i, c -> c.movedTo(emptyRect.centerX, first + i * pitch) }
        return copy(cards = all.mapIndexed { i, c ->
            val bottom = if (i < all.lastIndex) all[i + 1].topY else c.topY + width * 1.53f
            c.copy(centerY = if (i < all.lastIndex) (c.topY + bottom) / 2f else c.topY + width * 0.76f, bottomY = bottom)
        })
    }

    /** How often a row of quick taps on the stock turned over fewer cards than it should have. */
    var missedDraws = 0
        private set
    private var lastTaps = 1

    /** An ad or a popup swallowed the last touch, so a missing reaction is not the move's fault. */
    fun onInterrupted() {
        interrupted = true
        // A window right after the undo button: it probably wants something for it
        if (lastSig == UNDO) canUndo = false
    }

    fun chooseNextMove(board: BoardState): BotMove {
        if (!board.isGameScreen) return BotMove.Wait("Chưa thấy màn hình game Solitaire")
        if (board.foundations.all { it != null && it.rank == 13 }) return BotMove.GameWon

        hasNext = false
        observe(board)
        if (stockFails >= 6) return BotMove.Stuck("Bấm rút bài nhưng game không phản hồi")

        if (idleDraws == MAX_IDLE_DRAWS / 2) distrustStock()
        if (idleDraws > MAX_IDLE_DRAWS) return BotMove.Stuck("Rút mãi mà không đi thêm được nước nào, ván này có lẽ bí rồi")

        if (secondThoughts()) return undo(board)

        // Aces and twos are never needed on the tableau, and one lying ready is not worth walking past
        if (!solved) movesOf(table).firstOrNull {
            it.card >= 0 && it.card % 13 <= 1 && signature(it) !in banned &&
                (it.kind == Kind.TABLEAU_TO_FOUNDATION || (it.kind == Kind.DECK_TO_FOUNDATION && it.src == table.p - 1))
        }?.let { return play(board, it) }

        // On the way to a stock card chosen earlier: nothing new to think about until it shows up
        val top = if (table.p > 0) table.deck[table.p - 1] else -1
        if (pendingCard >= 0 && pendingCard != top && reachableNow(pendingCard)) {
            if (++pendingDraws <= 2 * table.n / table.drawCount + 4) return draw(board, pendingCard)
            // Twice around and it never showed up: the noted order must be wrong
            distrustStock()
        }
        pendingCard = -1

        if (plan.isNotEmpty()) {
            val next = movesOf(table).firstOrNull { signature(it) == plan.first() && plan.first() !in banned }
            if (next != null) return carryOut(board, next)
            plan.clear()
            solved = false
        }

        followTheWin()?.let { return carryOut(board, it) }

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
        val peeks = if (canUndo) moves.filter { uncoversUnknown(it) } else emptyList()
        val best = pick(if (peeks.isNotEmpty() && moves.size > 1) peeks else moves)
            ?: explore()
            ?: return BotMove.Stuck("Ván này bí rồi: đã thử hết mọi cách xếp mà không còn nước nào")
        if (winShare < HOPELESS) explore()?.let { return carryOut(board, it) }
        if (best.kind != Kind.DRAW && ++idleMoves > MAX_IDLE) {
            return BotMove.Stuck("Đi loanh quanh mãi không tiến triển, ván này có lẽ bí rồi")
        }
        return carryOut(board, best)
    }

    /** With every card known, the game is a puzzle that can be solved to the end. */
    private fun followTheWin(): Move? {
        val t = table
        if ((0 until t.n).any { t.deck[it] < 0 } || (0 until 7).any { i -> (0 until t.hid[i]).any { t.col[i][it] < 0 } }) return null
        val here = key(t) + "@" + t.p
        if (here == searched) return null
        val win = DealSearch().solve(t)
        solved = win != null
        if (win == null) {
            searched = here
            return null
        }
        if (win.isNotEmpty()) {
            plan.addAll(win.map(::signature))
            return win[0]
        }
        // Any move from which the simple way of playing still wins, preferably without drawing
        val scratch = KlondikeTable()
        return movesOf(t).filter { m ->
            scratch.copyFrom(t)
            apply(scratch, m)
            signature(m) !in banned && m.kind != Kind.FOUNDATION_TO_TABLEAU && key(scratch) !in visited && scratch.playOut() == 1f
        }.maxByOrNull { -drawCost(it) + if (it.kind == Kind.TABLEAU) -0.001f else 0f }
    }

    /**
     * This game looks lost, but the level comes back with the same cards: head for one that was never
     * seen, so that the next attempt knows more.
     */
    private fun explore(): Move? {
        val t = table
        if (!knowsStock) return null
        val here = key(t) + "?" + t.p
        if (here == searched) return null
        val unseen = unseenCards()
        val unknown = BooleanArray(52)
        for (c in unseen) unknown[c] = true
        val way = DealSearch(intArrayOf(30, 200)).explore(imagine(unseen, 0), unknown)
        if (way == null) {
            searched = here
            return null
        }
        plan.addAll(way.map(::signature))
        return way[0]
    }

    private fun distrustStock() {
        deal.stock.fill(-1)
        forget(table.n)
        plan.clear()
        solved = false
        surprises = 0
    }

    private fun carryOut(board: BoardState, best: Move): BotMove {
        if (best.kind == Kind.DRAW) return draw(board, -1)
        if ((best.kind == Kind.DECK_TO_TABLEAU || best.kind == Kind.DECK_TO_FOUNDATION) && best.src != table.p - 1) {
            pendingCard = best.card
            pendingDraws = 0
            return draw(board, best.card)
        }
        return play(board, best)
    }

    // ---- what is known -----------------------------------------------------------------------

    private fun observe(board: BoardState) {
        val untouched = isUntouched(board)
        lastBoard?.let { old ->
            // The level was started again, or another one
            val undealt = board.columns.sumOf { it.hiddenCount } - old.columns.sumOf { it.hiddenCount }
            if (undealt > 2 || untouched && lastSig != UNDO && !isUntouched(old)) reset()
        }
        val previous = lastBoard
        val changed = previous == null || previous.stateSignature() != board.stateSignature()
        val excused = interrupted
        interrupted = false
        if (!changed) {
            if (excused) {
                // Same position as before the interruption: simply do it again
            } else if (lastSig == UNDO) {
                canUndo = false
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
            if (lastSig == UNDO) {
                table.copyFrom(before)
            }
        }
        val inPlay = board.columns.sumOf { it.hiddenCount + it.cards.size } + board.foundations.sumOf { it?.rank ?: 0 }
        val size = (52 - inPlay).coerceIn(0, 24)
        val hidden = board.columns.sumOf { it.hiddenCount }

        val t = table
        for (i in 0 until 7) {
            val c = board.columns[i]
            t.hid[i] = c.hiddenCount
            t.len[i] = c.hiddenCount + c.cards.size
            for (k in 0 until c.hiddenCount) t.col[i][k] = -1
            c.cards.forEachIndexed { k, card -> t.col[i][c.hiddenCount + k] = id(card) }
        }
        for (s in 0 until 4) t.found[s] = board.foundationRankFor(Suit.entries[s])
        if (previous == null) recognizeDeal(board, untouched)
        var news = false
        for (i in 0 until 7) {
            val h = t.hid[i]
            // The lowest card of a column is the dealt one only until the column was emptied
            val fresh = h > 0 || previous != null && previous.columns[i].hiddenCount > 0
            if (t.len[i] > h && h < 7 && fresh && deal.learn(deal.dealt[i], h, t.col[i][h])) news = true
        }
        for (i in 0 until 7) for (k in 0 until minOf(7, t.hid[i])) {
            val c = deal.dealt[i][k]
            t.col[i][k] = if (c >= 0 && !isOpen(c, -1)) c else -1
        }
        if (changed) {
            if (!(lastSig == UNDO && size == t.n)) trackDeck(board, previous, size)
            if (knowsStock && readFromBook(board, size)) news = true
            if (news) {
                learned = true
                book.store()
            }
        }
        lastBoard = board

        val now = t.found.sum() * 100 - hidden * 100 - size
        if (now > progress) {
            progress = now
            idleMoves = 0
            idleDraws = 0
            banned.clear()
        }
        if (changed) visited += key(t)
    }

    private fun isUntouched(board: BoardState) = board.foundations.all { it == null } &&
        board.columns.withIndex().all { (i, c) -> c.hiddenCount == i && c.cards.size == 1 }

    private fun recognizeDeal(board: BoardState, untouched: Boolean) {
        val old = if (untouched) book.open(board.columns.map { id(it.cards[0]) }) else book.recall(table)
        deal = old ?: Deal()
        knowsStock = old != null
    }

    /**
     * The pile holds what the level started with, minus the cards that lie in the open by now: each of
     * them was the waste card once and is noted. Returns whether the waste card was news.
     */
    private fun readFromBook(board: BoardState, size: Int): Boolean {
        val t = table
        val left = (0 until 24).filter { deal.stock[it] < 0 || !isOpen(deal.stock[it], -1) }
        if (left.size != size) return false
        val top = board.wasteCard?.let(::id) ?: -1
        var news = false
        if (top >= 0) {
            val at = left.indexOfFirst { deal.stock[it] == top }
            if (at >= 0 && (board.hasStock || at == size - 1)) {
                t.p = at + 1
                deckSynced = true
            } else if (deckSynced && (at < 0 || !board.hasStock)) {
                news = deal.learn(deal.stock, left[t.p - 1], top)
            } else {
                return false
            }
        }
        for (i in 0 until size) t.deck[i] = deal.stock[left[i]]
        return news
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
                repeat(lastTaps) { p = t.drawn(p) }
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
                if (lastSig == STOCK && lastTaps > 1) missedDraws++ else if (lastSig == STOCK && ++surprises >= 3) distrustStock()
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

    private fun uncoversUnknown(m: Move): Boolean {
        val t = table
        return when (m.kind) {
            Kind.TABLEAU -> m.at > 0 && m.at == t.hid[m.src] && t.col[m.src][m.at - 1] < 0
            Kind.TABLEAU_TO_FOUNDATION -> t.hid[m.src] > 0 && t.len[m.src] == t.hid[m.src] + 1 && t.col[m.src][t.hid[m.src] - 1] < 0
            else -> false
        }
    }

    /**
     * The last move uncovered a new card. Knowing it now, would another move have been better? Then
     * take the move back: the card stays known.
     */
    private fun secondThoughts(): Boolean {
        val m = lastMove ?: return false
        lastMove = null
        if (!canUndo || m.card % 13 <= 1) return false
        val now = KlondikeTable().also { it.copyFrom(table) }
        if (now.hid.sum() != before.hid.sum() - 1 || lastSig != signature(m)) return false
        val depth = before.hid[m.src] - 1
        if (before.col[m.src][depth] >= 0) return false // knew that card already
        before.col[m.src][depth] = deal.dealt[m.src][depth]
        val key = key(now)
        visited -= key
        table.copyFrom(before)
        val moves = candidates()
        val at = moves.indexOfFirst { signature(it) == signature(m) }
        var back = false
        if (at >= 0 && moves.size > 1) {
            back = if (moves.any { uncoversUnknown(it) }) {
                true
            } else {
                val best = pick(moves)
                best != null && best !== moves[at] && value[moves.indexOf(best)] > value[at] + UNDO_GAIN
            }
        }
        table.copyFrom(now)
        if (!back) visited += key
        return back
    }

    private fun undo(board: BoardState): BotMove {
        lastSig = UNDO
        hasNext = false
        plan.clear()
        pendingCard = -1
        next.copyFrom(before)
        hasNext = true
        return BotMove.Tap(board.screenWidth * 0.78f, board.screenHeight * 0.88f, "Lùi lại, thử nước khác", UNDO)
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

    private fun pick(moves: List<Move>): Move? {
        winShare = 1f
        if (moves.size <= 1) return moves.firstOrNull()
        value = FloatArray(moves.size)
        val wins = IntArray(moves.size)

        val unseen = unseenCards()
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
            for (r in round) for (k in field.indices) {
                total[field[k]] += r[k]
                if (r[k] == 1f) wins[field[k]]++
            }
            done += count
            for (k in field) value[k] = total[k] / done + bias[k]
            field = field.sortedByDescending { total[it] / done + bias[it] }.take(keep)
            if (field.size == 1) break
        }
        winShare = wins[field[0]] / done.toFloat()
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

    private fun unseenCards(): IntArray =
        (0 until 52).filter { c -> !isOpen(c, -1) && (0 until table.n).none { table.deck[it] == c } && (0 until 7).none { i -> (0 until table.hid[i]).any { table.col[i][it] == c } } }.toIntArray()

    /** The table with the unknown cards dealt at random. */
    private fun imagine(unseen: IntArray, s: Int): KlondikeTable {
        val cards = unseen.copyOf()
        cards.shuffle(Random((seed + deal.plays) * 1_000_003 + s))
        val world = KlondikeTable()
        world.copyFrom(table)
        var u = 0
        for (i in 0 until 7) for (k in 0 until world.hid[i]) if (world.col[i][k] < 0) world.col[i][k] = cards.getOrElse(u++) { 0 }
        for (i in 0 until world.n) if (world.deck[i] < 0) world.deck[i] = cards.getOrElse(u++) { 0 }
        return world
    }

    private fun sample(moves: List<Move>, field: List<Int>, unseen: IntArray, s: Int): FloatArray {
        val world = imagine(unseen, s)
        val play = KlondikeTable()
        return FloatArray(field.size) { k ->
            play.copyFrom(world)
            apply(play, moves[field[k]])
            play.playOut()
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
        before.copyFrom(table)
        lastMove = m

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
        // As long as only cards already noted come by, there is no need to look at each of them
        var taps = 0
        var recycleAt = 0
        do {
            if (next.p >= next.n) recycleAt = taps + 1
            next.p = next.drawn(next.p)
            taps++
            val top = if (next.p > 0) next.deck[next.p - 1] else NONE
        } while (knowsStock && deckSynced && wanted >= 0 && taps < MAX_TAPS && top != -1 && top != wanted)
        lastTaps = taps
        idleDraws += taps
        pendingDraws += taps - 1
        hasNext = true
        val why = if (wanted >= 0) "Rút bài (tìm ${label(wanted)})" else "Rút bài"
        return BotMove.Tap(board.stockRect.centerX, board.stockRect.centerY, why, STOCK, taps, recycleAt)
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
        const val HOPELESS = 0.03f
        const val UNDO = "UNDO"
        const val UNDO_GAIN = 0.01f
        const val MAX_ATTEMPTS = 4
        const val MAX_IDLE = 60
        const val MAX_TAPS = 10
        const val MAX_IDLE_DRAWS = 120
        const val MAX_POSITIONS = 5000
        const val MAX_RESCUES = 3
        // As shares of a won game; higher values save more draws but lose games
        const val DRAW_COST = 0.0007f
        const val RECYCLE_COST = 0.004f
    }
}
