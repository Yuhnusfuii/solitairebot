package com.yuhnusfuii.solitairebot.engine

/**
 * The cards of one level as far as they were ever seen: [dealt] by column and depth, [stock] in the
 * order the untouched pile is drawn. -1 is unknown.
 */
internal class Deal(val dealt: Array<IntArray> = Array(7) { IntArray(7) { -1 } }, val stock: IntArray = IntArray(24) { -1 }) {
    var plays = 0

    private fun piles() = dealt.asList() + listOf(stock)

    /** Notes a card at its place; it cannot be anywhere else then. Returns whether that was news. */
    fun learn(pile: IntArray, at: Int, card: Int): Boolean {
        if (card < 0 || pile[at] == card) return false
        for (p in piles()) for (i in p.indices) if (p[i] == card) p[i] = -1
        pile[at] = card
        return true
    }

    fun encode(): String = plays.toString() + ":" +
        (0 until 7).joinToString("") { i -> text(dealt[i].copyOf(i + 1)) } + text(stock)

    private fun text(cards: IntArray) = String(CharArray(cards.size) { if (cards[it] < 0) '.' else FIRST + cards[it] })

    companion object {
        private const val FIRST = '0'

        fun decode(s: String): Deal? {
            val cards = s.substringAfter(':', "")
            if (cards.length != 52) return null
            val ids = cards.map { if (it == '.') -1 else it - FIRST }
            val real = ids.filter { it >= 0 }
            if (real.any { it > 51 } || real.size != real.toSet().size) return null
            val deal = Deal()
            deal.plays = s.substringBefore(':').toIntOrNull() ?: return null
            var at = 0
            for (i in 0 until 7) for (k in 0..i) deal.dealt[i][k] = ids[at++]
            for (i in 0 until 24) deal.stock[i] = ids[at++]
            return deal
        }
    }
}

/** Remembers the levels played so far, because the game deals the same level the same way every time. */
class DealBook(saved: String = "", private val save: (String) -> Unit = {}) {
    private val deals = ArrayList(saved.lines().mapNotNull { Deal.decode(it) })

    /** The level that starts with these seven open cards; a new page if it was never played. */
    internal fun open(cards: List<Int>): Deal {
        val deal = deals.firstOrNull { d -> (0 until 7).all { d.dealt[it][it] == cards[it] } }
            ?: Deal().also { d -> for (i in 0 until 7) d.dealt[i][i] = cards[i] }
        deal.plays++
        deals.remove(deal)
        deals += deal
        while (deals.size > MAX_DEALS) deals.removeAt(0)
        store()
        return deal
    }

    /** The level a game already under way belongs to, or null if that is not certain. */
    internal fun recall(t: KlondikeTable): Deal? = deals.filter { d ->
        var same = 0
        var other = 0
        for (i in 0 until 7) if (t.hid[i] > 0 && d.dealt[i][t.hid[i]] >= 0) {
            if (d.dealt[i][t.hid[i]] == t.col[i][t.hid[i]]) same++ else other++
        }
        same >= 3 && other == 0
    }.singleOrNull()

    internal fun store() = save(deals.joinToString("\n") { it.encode() })

    private companion object {
        const val MAX_DEALS = 300
    }
}
