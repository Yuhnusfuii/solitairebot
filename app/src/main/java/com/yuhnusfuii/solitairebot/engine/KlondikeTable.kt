package com.yuhnusfuii.solitairebot.engine

/**
 * Compact mutable Klondike position used for simulated games.
 * A card is suit * 13 + (rank - 1) with suits in Suit order (two red, then two black); -1 is unknown.
 */
internal class KlondikeTable {
    val col = Array(7) { IntArray(24) }   // face-down cards first, then the face-up run
    val len = IntArray(7)
    val hid = IntArray(7)
    val found = IntArray(4)
    val deck = IntArray(24)               // waste bottom..top, then stock in drawing order
    var n = 0                             // cards in the deck
    var p = 0                             // how many of them lie in the waste
    var drawCount = 3

    fun copyFrom(o: KlondikeTable) {
        for (i in 0 until 7) o.col[i].copyInto(col[i], 0, 0, o.len[i])
        o.len.copyInto(len)
        o.hid.copyInto(hid)
        o.found.copyInto(found)
        o.deck.copyInto(deck, 0, 0, o.n)
        n = o.n
        p = o.p
        drawCount = o.drawCount
    }

    fun top(i: Int) = if (len[i] == 0) NONE else col[i][len[i] - 1]

    fun toFoundation(c: Int) = found[c / 13] == c % 13

    /** Next waste size after tapping the stock (which recycles when it is empty). */
    fun drawn(from: Int) = if (from >= n) 0 else minOf(from + drawCount, n)

    /** Calls [visit] with every deck index that can become the waste top, nearest first, until it returns true. */
    inline fun reachable(visit: (Int) -> Boolean) {
        if (p > 0 && visit(p - 1)) return
        var q = p
        while (q < n) {
            q = minOf(q + drawCount, n)
            if (visit(q - 1)) return
        }
        q = 0
        while (q < n) {
            q = minOf(q + drawCount, n)
            if (visit(q - 1)) return
        }
    }

    fun takeDeck(i: Int): Int {
        val c = deck[i]
        deck.copyInto(deck, i, i + 1, n)
        n--
        p = i
        return c
    }

    fun put(dst: Int, c: Int) {
        col[dst][len[dst]++] = c
    }

    /** Moves the run starting at index [k] of column [src]. */
    fun moveRun(src: Int, k: Int, dst: Int) {
        val count = len[src] - k
        col[src].copyInto(col[dst], len[dst], k, len[src])
        len[dst] += count
        len[src] = k
        reveal(src)
    }

    fun popToFoundation(src: Int) {
        found[top(src) / 13]++
        len[src]--
        reveal(src)
    }

    private fun reveal(i: Int) {
        if (len[i] > 0 && len[i] == hid[i]) hid[i]--
    }

    fun won() = found[0] + found[1] + found[2] + found[3] == 52

    private fun safe(c: Int): Boolean {
        val r = c % 13
        return r <= 1 || if (c < 26) minOf(found[2], found[3]) >= r else minOf(found[0], found[1]) >= r
    }

    /** Finishes the game with a quick greedy policy: 1 for a win, otherwise a small credit for progress. */
    fun playOut(): Float {
        while (step()) { /* every step is irreversible progress, so this ends */ }
        if (won()) return 1f
        return 0.12f * (found.sum() / 52f) + 0.12f * ((21 - hid.sum()) / 21f)
    }

    private fun step(): Boolean {
        for (i in 0 until 7) {
            val c = top(i)
            if (c >= 0 && toFoundation(c) && safe(c)) {
                popToFoundation(i)
                return true
            }
        }
        // Uncover a face-down card, from the deepest column first
        var bestSrc = -1
        var bestDst = -1
        for (s in 0 until 7) {
            if (hid[s] == 0 || (bestSrc >= 0 && hid[s] <= hid[bestSrc])) continue
            val d = target(col[s][hid[s]], s)
            if (d >= 0) {
                bestSrc = s
                bestDst = d
            }
        }
        if (bestSrc >= 0) {
            moveRun(bestSrc, hid[bestSrc], bestDst)
            return true
        }
        for (i in 0 until 7) if (hid[i] > 0 && len[i] == hid[i] + 1 && toFoundation(top(i))) {
            popToFoundation(i)
            return true
        }
        // Deck cards: foundation first, then the placement that helps the tableau most
        var bestI = -1
        var bestD = -1
        var bestScore = -1
        var played = false
        reachable { i ->
            val c = deck[i]
            if (toFoundation(c)) {
                takeDeck(i)
                found[c / 13]++
                played = true
                true
            } else {
                val d = target(c, -1)
                if (d >= 0) {
                    var score = if (c % 13 == 12) 1 else 0
                    for (s in 0 until 7) if (hid[s] > 0 && fits(col[s][hid[s]], c)) score = 10 + hid[s]
                    if (score > bestScore) {
                        bestScore = score
                        bestI = i
                        bestD = d
                    }
                }
                false
            }
        }
        if (played) return true
        if (bestI >= 0) {
            put(bestD, takeDeck(bestI))
            return true
        }
        for (i in 0 until 7) if (len[i] > 0 && toFoundation(top(i))) {
            popToFoundation(i)
            return true
        }
        // Clear a column when a king is waiting for it
        if (kingWaiting()) for (s in 0 until 7) if (hid[s] == 0 && len[s] > 0 && col[s][0] % 13 != 12) {
            val d = target(col[s][0], s)
            if (d >= 0) {
                moveRun(s, 0, d)
                return true
            }
        }
        return false
    }

    private fun kingWaiting(): Boolean {
        for (i in 0 until 7) if (hid[i] > 0 && col[i][hid[i]] % 13 == 12) return true
        var found = false
        reachable { i ->
            found = deck[i] % 13 == 12
            found
        }
        return found
    }

    private fun target(c: Int, except: Int): Int {
        for (d in 0 until 7) if (d != except && fits(c, top(d))) return d
        return -1
    }

    companion object {
        const val NONE = -2

        /** Whether [c] may be placed on [on] ([NONE] = empty column). */
        fun fits(c: Int, on: Int) =
            if (on == NONE) c % 13 == 12 else on % 13 == c % 13 + 1 && (on < 26) != (c < 26)
    }
}
