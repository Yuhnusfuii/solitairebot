package com.yuhnusfuii.solitairebot.engine

import com.yuhnusfuii.solitairebot.engine.KlondikeTable.Companion.NONE
import com.yuhnusfuii.solitairebot.engine.KlondikeTable.Companion.fits

internal enum class Kind { TABLEAU, TABLEAU_TO_FOUNDATION, DECK_TO_TABLEAU, DECK_TO_FOUNDATION, FOUNDATION_TO_TABLEAU, DRAW }

/** [src] is a column, a deck index or a suit; [at] the index of the card inside column [src]. */
internal class Move(val kind: Kind, val card: Int, val src: Int, val dst: Int, val at: Int = 0)

/** Every sensible move; a deck card counts as playable if drawing can bring it to the top. */
internal fun movesOf(t: KlondikeTable): List<Move> {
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
    var tried = 0
    t.reachable { i ->
        val c = t.deck[i]
        if (c < 0) {
            unknown = true
        } else if (tried and (1 shl i) == 0) {
            tried = tried or (1 shl i)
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

internal fun apply(t: KlondikeTable, m: Move) {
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
