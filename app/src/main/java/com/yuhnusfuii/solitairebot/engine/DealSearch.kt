package com.yuhnusfuii.solitairebot.engine

import java.util.stream.Collectors

/**
 * Looks for a sequence of moves that wins a deal of which every card is known. Keeps the most
 * promising positions of each depth, judged by how far a quick game from there gets, and starts over
 * with more of them if that finds nothing.
 */
internal class DealSearch(private val widths: IntArray = intArrayOf(30, 300, 2000)) {

    private class Path(val before: Path?, val move: Move)
    private class Node(val t: KlondikeTable, val path: Path?, val hash: Long, val score: Float)

    /** The moves up to a position that [KlondikeTable.playOut] wins, or null if no win was found. */
    fun solve(start: KlondikeTable): List<Move>? {
        if (copy(start).playOut() == 1f) return emptyList()
        for (width in widths) solve(start, width)?.let { return it }
        return null
    }

    /**
     * The moves up to and including the next one that uncovers a card never seen before.
     * [world] is the table with the unknown cards filled in at random; [unknown] tells which ones those
     * are, because the way there must not rely on them.
     */
    fun explore(world: KlondikeTable, unknown: BooleanArray): List<Move>? {
        for (width in widths) solve(world, width, unknown)?.let { return it }
        return null
    }

    private fun solve(start: KlondikeTable, width: Int, unknown: BooleanArray? = null): List<Move>? {
        val seen = hashSetOf(hash(start))
        var level = listOf(Node(copy(start), null, 0, 0f))
        for (depth in 0 until MAX_DEPTH) {
            val children = level.parallelStream().flatMap { node ->
                movesOf(node.t).filter {
                    unknown == null || !unknown[it.card] || it.kind != Kind.DECK_TO_TABLEAU && it.kind != Kind.DECK_TO_FOUNDATION
                }.map { m ->
                    val t = copy(node.t)
                    apply(t, m)
                    Node(t, Path(node.path, m), hash(t), 0f)
                }.stream()
            }.collect(Collectors.toList()).filter { seen.add(it.hash) }
            if (children.isEmpty()) return null
            if (unknown != null) {
                val found = children.filter { n -> (0 until 7).any { n.t.len[it] > 0 && unknown[n.t.col[it][n.t.hid[it]]] } }
                if (found.isNotEmpty()) return steps(found.maxByOrNull { judge(it.t) }!!)
            }
            val judged = children.parallelStream().map { Node(it.t, it.path, it.hash, judge(it.t)) }.collect(Collectors.toList())
            val best = judged.maxByOrNull { it.score }!!
            if (best.score >= 1f && unknown == null) return steps(best)
            level = judged.sortedByDescending { it.score }.take(width)
        }
        return null
    }

    private fun steps(n: Node) = generateSequence(n.path) { it.before }.map { it.move }.toList().asReversed()

    private fun judge(t: KlondikeTable): Float {
        val reach = copy(t).playOut()
        if (reach == 1f) return 1f
        // Between equals prefer the position that is further along itself
        return reach + 0.05f * (21 - t.hid.sum()) / 21f + 0.02f * (24 - t.n) / 24f + 0.02f * t.found.sum() / 52f
    }

    private fun copy(t: KlondikeTable) = KlondikeTable().also { it.copyFrom(t) }

    /** Layouts that only swap columns are the same. */
    private fun hash(t: KlondikeTable): Long {
        var sum = 0L
        for (i in 0 until 7) {
            var h = t.hid[i] + 1L
            for (k in 0 until t.len[i]) h = mix(h * 64 + t.col[i][k] + 1)
            sum += h
        }
        var h = sum
        for (s in 0 until 4) h = h * 14 + t.found[s]
        return mix(mix(h) * 25 + t.p)
    }

    private fun mix(x: Long): Long {
        var h = x * -7046029254386353131L
        h = h xor (h ushr 32)
        h *= -4417276706812531889L
        return h xor (h ushr 29)
    }

    private companion object {
        const val MAX_DEPTH = 150
    }
}
