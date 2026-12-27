package com.yuhnusfuii.solitairebot.engine

import com.yuhnusfuii.solitairebot.model.BoardState
import com.yuhnusfuii.solitairebot.model.BotMove
import com.yuhnusfuii.solitairebot.model.DetectedCard
import com.yuhnusfuii.solitairebot.model.Suit

/**
 * Smart Klondike Solitaire move selector with safe foundation rules,
 * face-down uncovering priority, and loop prevention.
 */
class SolitaireSolver {

    private val recentMoves = ArrayDeque<String>()
    private var consecutiveStockTaps = 0
    private var lastStateSig = ""
    private var sameStateCount = 0

    fun reset() {
        recentMoves.clear()
        consecutiveStockTaps = 0
        lastStateSig = ""
        sameStateCount = 0
    }

    fun chooseNextMove(board: BoardState): BotMove {
        if (!board.isGameScreen) {
            return BotMove.Wait("Chưa thấy màn hình game Solitaire")
        }

        // Check if game is won (all 4 foundations at K)
        if (board.foundations.all { it != null && it.rank == 13 }) {
            return BotMove.GameWon
        }

        val stateSig = board.stateSignature()
        if (stateSig == lastStateSig) {
            sameStateCount++
            if (sameStateCount >= 8) {
                return BotMove.Stuck("Màn hình không thay đổi sau nhiều lần thử")
            }
        } else {
            lastStateSig = stateSig
            sameStateCount = 0
        }

        // 1. Safe Foundation moves from Tableau top cards (A, 2 always; higher if safe)
        for (col in board.columns) {
            val top = col.topCard ?: continue
            val currentF = board.foundationRankFor(top.suit)
            if (top.canStackOnFoundation(currentF) && isSafeFoundationMove(top, board)) {
                val fIdx = board.findFoundationIndex(top.suit)
                val fRect = board.foundationRects[fIdx]
                val sig = "T${col.index}->F$fIdx:${top.shortLabel()}"
                if (!isRecent(sig)) {
                    return recordMove(
                        BotMove.Drag(
                            startX = top.centerX,
                            startY = top.centerY,
                            endX = fRect.centerX,
                            endY = fRect.centerY,
                            description = "${top.shortLabel()} → Foundation ${fIdx + 1}",
                            signature = sig
                        ),
                        resetStock = true
                    )
                }
            }
        }

        // 2. Safe Foundation move from Waste
        board.wasteCard?.let { waste ->
            val currentF = board.foundationRankFor(waste.suit)
            if (waste.canStackOnFoundation(currentF) && isSafeFoundationMove(waste, board)) {
                val fIdx = board.findFoundationIndex(waste.suit)
                val fRect = board.foundationRects[fIdx]
                val sig = "W->F$fIdx:${waste.shortLabel()}"
                if (!isRecent(sig)) {
                    return recordMove(
                        BotMove.Drag(
                            startX = waste.centerX,
                            startY = waste.centerY,
                            endX = fRect.centerX,
                            endY = fRect.centerY,
                            description = "Waste ${waste.shortLabel()} → Foundation ${fIdx + 1}",
                            signature = sig
                        ),
                        resetStock = true
                    )
                }
            }
        }

        // 3. Tableau -> Tableau moves that uncover hidden cards (prefer columns with most hidden cards)
        val tableauMoves = mutableListOf<Pair<Int, BotMove.Drag>>()
        for (src in board.columns) {
            if (src.cards.isEmpty()) continue
            val baseCard = src.cards.first()

            for (dst in board.columns) {
                if (dst.index == src.index) continue

                if (dst.isEmpty) {
                    // Only move a King to an empty column if it uncovers hidden cards
                    if (baseCard.rank == 13 && src.hiddenCount > 0) {
                        val sig = "T${src.index}->T${dst.index}:${baseCard.shortLabel()}"
                        if (!isRecent(sig)) {
                            val score = 80 + src.hiddenCount * 10
                            tableauMoves.add(
                                score to BotMove.Drag(
                                    startX = baseCard.centerX,
                                    startY = baseCard.centerY,
                                    endX = dst.emptyRect.centerX,
                                    endY = dst.emptyRect.centerY,
                                    description = "${baseCard.shortLabel()} (C${src.index + 1}) → Trống (C${dst.index + 1})",
                                    signature = sig
                                )
                            )
                        }
                    }
                    continue
                }

                val dstTop = dst.topCard ?: continue
                if (baseCard.canStackOnTableau(dstTop)) {
                    // Only useful if it uncovers a hidden card OR clears a column to make room for a King
                    val useful = src.hiddenCount > 0 || board.columns.any { it.hiddenCount > 0 && it.cards.firstOrNull()?.rank == 13 }
                    if (useful) {
                        val sig = "T${src.index}->T${dst.index}:${baseCard.shortLabel()}"
                        val revSig = "T${dst.index}->T${src.index}:${baseCard.shortLabel()}"
                        if (!isRecent(sig) && !isRecent(revSig)) {
                            val score = (if (src.hiddenCount > 0) 100 else 50) + src.hiddenCount * 10
                            tableauMoves.add(
                                score to BotMove.Drag(
                                    startX = baseCard.centerX,
                                    startY = baseCard.centerY,
                                    endX = dstTop.centerX,
                                    endY = dstTop.centerY,
                                    description = "${baseCard.shortLabel()} (C${src.index + 1}) → ${dstTop.shortLabel()} (C${dst.index + 1})",
                                    signature = sig
                                )
                            )
                        }
                    }
                }
            }
        }
        tableauMoves.maxByOrNull { it.first }?.let { (_, move) ->
            return recordMove(move, resetStock = true)
        }

        // 4. Waste -> Tableau
        board.wasteCard?.let { waste ->
            for (dst in board.columns) {
                if (dst.isEmpty && waste.rank == 13) {
                    val sig = "W->T${dst.index}:${waste.shortLabel()}"
                    if (!isRecent(sig)) {
                        return recordMove(
                            BotMove.Drag(
                                startX = waste.centerX,
                                startY = waste.centerY,
                                endX = dst.emptyRect.centerX,
                                endY = dst.emptyRect.centerY,
                                description = "Waste ${waste.shortLabel()} → Trống (C${dst.index + 1})",
                                signature = sig
                            ),
                            resetStock = true
                        )
                    }
                } else {
                    val dstTop = dst.topCard ?: continue
                    if (waste.canStackOnTableau(dstTop)) {
                        val sig = "W->T${dst.index}:${waste.shortLabel()}"
                        if (!isRecent(sig)) {
                            return recordMove(
                                BotMove.Drag(
                                    startX = waste.centerX,
                                    startY = waste.centerY,
                                    endX = dstTop.centerX,
                                    endY = dstTop.centerY,
                                    description = "Waste ${waste.shortLabel()} → ${dstTop.shortLabel()} (C${dst.index + 1})",
                                    signature = sig
                                ),
                                resetStock = true
                            )
                        }
                    }
                }
            }
        }

        // 5. Any remaining Foundation move (even if not strictly "safe", better than stalling)
        for (col in board.columns) {
            val top = col.topCard ?: continue
            val currentF = board.foundationRankFor(top.suit)
            if (top.canStackOnFoundation(currentF)) {
                val fIdx = board.findFoundationIndex(top.suit)
                val fRect = board.foundationRects[fIdx]
                val sig = "T${col.index}->F$fIdx:${top.shortLabel()}:any"
                if (!isRecent(sig)) {
                    return recordMove(
                        BotMove.Drag(
                            startX = top.centerX,
                            startY = top.centerY,
                            endX = fRect.centerX,
                            endY = fRect.centerY,
                            description = "${top.shortLabel()} → Foundation ${fIdx + 1}",
                            signature = sig
                        ),
                        resetStock = true
                    )
                }
            }
        }

        // 6. Tap Stock pile to draw next card (or recycle waste)
        if (board.hasStock || board.wasteCard != null) {
            if (consecutiveStockTaps >= 28) {
                return BotMove.Stuck("Đã xoay hết bộ bài mà không còn nước đi")
            }
            consecutiveStockTaps++
            return BotMove.Tap(
                x = board.stockRect.centerX,
                y = board.stockRect.centerY,
                description = "Rút bài (${consecutiveStockTaps})",
                signature = "STOCK"
            )
        }

        return BotMove.Stuck("Không tìm thấy nước đi hợp lệ")
    }

    private fun isSafeFoundationMove(card: DetectedCard, board: BoardState): Boolean {
        if (card.rank <= 2) return true
        val oppSuits = if (card.suit.isRed) {
            listOf(Suit.SPADES, Suit.CLUBS)
        } else {
            listOf(Suit.HEARTS, Suit.DIAMONDS)
        }
        val minOpp = oppSuits.minOf { board.foundationRankFor(it) }
        return minOpp >= card.rank - 1
    }

    private fun isRecent(sig: String): Boolean = recentMoves.contains(sig)

    private fun recordMove(move: BotMove.Drag, resetStock: Boolean): BotMove {
        recentMoves.addLast(move.signature)
        if (recentMoves.size > 12) recentMoves.removeFirst()
        if (resetStock) consecutiveStockTaps = 0
        return move
    }
}
