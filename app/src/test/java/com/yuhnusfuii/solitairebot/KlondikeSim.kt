package com.yuhnusfuii.solitairebot

import com.yuhnusfuii.solitairebot.model.BoardState
import com.yuhnusfuii.solitairebot.model.BotMove
import com.yuhnusfuii.solitairebot.model.DetectedCard
import com.yuhnusfuii.solitairebot.model.PileRect
import com.yuhnusfuii.solitairebot.model.Suit
import com.yuhnusfuii.solitairebot.model.TableauColumn
import kotlin.random.Random

/** Rule-checking Klondike table: an illegal move fails the test. */
class KlondikeSim(seed: Int, private val drawCount: Int) {
    private class C(val rank: Int, val suit: Suit) {
        val label get() = DetectedCard(rank, suit, 0f, 0f, 0f, 0f).shortLabel()
    }

    private val deck = Suit.entries.flatMap { s -> (1..13).map { C(it, s) } }.shuffled(Random(seed)).toMutableList()
    private val hidden = List(7) { i -> MutableList(i) { deck.removeLast() } }
    private val up = List(7) { mutableListOf(deck.removeLast()) }
    private val stock = deck.toMutableList()
    private val waste = mutableListOf<C>()
    private val found = IntArray(4)
    val won get() = found.all { it == 13 }
    var undos = 0
    private var last: (() -> Unit)? = null

    private fun remember() {
        val piles = hidden + up + listOf(stock, waste)
        val copies = piles.map { it.toList() }
        val f = found.copyOf()
        last = {
            piles.forEachIndexed { i, p -> p.clear(); p += copies[i] }
            f.copyInto(found)
        }
    }

    fun board(): BoardState {
        fun d(c: C) = DetectedCard(c.rank, c.suit, 0f, 0f, 0f, 0f)
        val r = PileRect(0f, 0f, 100f, 150f)
        return BoardState(
            Suit.entries.map { s -> found[s.ordinal].takeIf { it > 0 }?.let { d(C(it, s)) } }, List(4) { r },
            waste.lastOrNull()?.let(::d), r, stock.isNotEmpty(), r,
            (0 until 7).map { TableauColumn(it, hidden[it].size, up[it].map(::d), r) }, 1080, 2400,
            wasteFan = minOf(3, waste.size)
        )
    }

    fun apply(sig: String) {
        if (sig == "UNDO") {
            // The game takes back a single move only
            checkNotNull(last) { "nothing to undo" }()
            last = null
            undos++
            return
        }
        remember()
        if (sig == "STOCK") {
            if (stock.isEmpty()) {
                stock += waste.reversed()
                waste.clear()
            } else {
                repeat(minOf(drawCount, stock.size)) { waste += stock.removeLast() }
            }
            return
        }
        val from = sig.substringBefore("->")
        val to = sig.substringAfter("->")
        val label = to.substringAfter(":").substringBefore(":")
        val moving: List<C> = when (from[0]) {
            'W' -> listOf(waste.removeLast())
            'F' -> Suit.entries.first { label.endsWith(it.symbol) }.let { listOf(C(found[it.ordinal]--, it)) }
            else -> {
                val col = up[from[1].digitToInt()]
                val at = col.indexOfFirst { it.label == label }
                check(at >= 0) { "$sig: card not there" }
                col.subList(at, col.size).toList().also { repeat(it.size) { col.removeLast() } }
            }
        }
        check(moving[0].label == label) { "$sig: wrong card" }
        if (to[0] == 'F') {
            check(moving.size == 1 && ++found[moving[0].suit.ordinal] == moving[0].rank) { "$sig: illegal" }
        } else {
            val d = to[1].digitToInt()
            val top = up[d].lastOrNull()
            check(
                if (top == null) hidden[d].isEmpty() && moving[0].rank == 13
                else top.rank == moving[0].rank + 1 && top.suit.isRed != moving[0].suit.isRed
            ) { "$sig: illegal" }
            up[d] += moving
        }
        for (i in 0 until 7) if (up[i].isEmpty() && hidden[i].isNotEmpty()) up[i] += hidden[i].removeLast()
    }

    /** Carries out what the bot wants; false if it gave up. */
    fun play(m: BotMove): Boolean {
        when (m) {
            is BotMove.Drag -> apply(m.signature)
            is BotMove.Tap -> repeat(m.times) { apply(m.signature) }
            else -> return false
        }
        return true
    }

    companion object {
        fun winRate(games: Int, drawCount: Int, firstSeed: Int = 0, solver: () -> (BoardState) -> BotMove): Double =
            (firstSeed until firstSeed + games).toList().parallelStream().filter { seed ->
                val sim = KlondikeSim(seed, drawCount)
                val next = solver()
                var steps = 0
                while (!sim.won && steps++ < 1500) {
                    if (!sim.play(next(sim.board()))) break
                }
                sim.won
            }.count().toDouble() / games
    }
}
