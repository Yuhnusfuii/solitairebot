package com.yuhnusfuii.solitairebot.model

enum class Suit(val symbol: String, val isRed: Boolean) {
    HEARTS("♥", true),
    DIAMONDS("♦", true),
    SPADES("♠", false),
    CLUBS("♣", false)
}

data class DetectedCard(
    val rank: Int, // 1 = A, 2..10, 11 = J, 12 = Q, 13 = K
    val suit: Suit,
    val centerX: Float,
    val centerY: Float,
    val topY: Float,
    val bottomY: Float,
    val confidence: Float = 1f
) {
    val rankLabel: String
        get() = when (rank) {
            1 -> "A"
            11 -> "J"
            12 -> "Q"
            13 -> "K"
            else -> rank.toString()
        }

    fun shortLabel(): String = "$rankLabel${suit.symbol}"

    /** Standard Klondike tableau rule: alternating color, descending rank. */
    fun canStackOnTableau(target: DetectedCard): Boolean {
        return this.suit.isRed != target.suit.isRed && this.rank == target.rank - 1
    }

    /** Same suit, ascending rank. */
    fun canStackOnFoundation(currentTopRank: Int): Boolean {
        return this.rank == currentTopRank + 1
    }
}

data class PileRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

data class TableauColumn(
    val index: Int, // 0..6
    val hiddenCount: Int,
    val cards: List<DetectedCard>,
    val emptyRect: PileRect
) {
    val topCard: DetectedCard? get() = cards.lastOrNull()
    val isEmpty: Boolean get() = hiddenCount == 0 && cards.isEmpty()
}

/** What covers the table when the board itself cannot be read. */
enum class Popup {
    /** Nothing of the game is visible: an ad or another app. */
    NONE,
    /** One of the game's own windows in front of the darkened table. */
    DIALOG,
    /** The game declared the deal lost ("NO MOVES!" / "OH NO!"). */
    NO_MOVES
}

data class BoardState(
    val foundations: List<DetectedCard?>, // 4 piles
    val foundationRects: List<PileRect>,
    val wasteCard: DetectedCard?,
    val wasteRect: PileRect,
    val hasStock: Boolean,
    val stockRect: PileRect,
    val columns: List<TableauColumn>,
    val screenWidth: Int,
    val screenHeight: Int,
    val isGameScreen: Boolean = true,
    /** Something on the board could not be read consistently (animation, overlay, misread glyph). */
    val unreadable: Boolean = false,
    /** How many waste cards are visible side by side (0..3). */
    val wasteFan: Int = if (wasteCard == null) 0 else 1,
    /** Only meaningful when [isGameScreen] is false. */
    val popup: Popup = Popup.NONE,
    /** The "play again" button of the window that ends a lost game. */
    val replayButton: PileRect? = null,
    /** The piles that could not be read: 0..3 foundations, [WASTE], [COLUMN] + 0..6 columns. */
    val doubtful: Set<Int> = emptySet()
) {
    companion object {
        const val WASTE = 4
        const val COLUMN = 5
    }

    fun foundationRankFor(suit: Suit): Int {
        var best = 0
        for (c in foundations) {
            if (c != null && c.suit == suit && c.rank > best) {
                best = c.rank
            }
        }
        return best
    }

    fun findFoundationIndex(suit: Suit): Int {
        // Prefer matching non-empty pile
        for (i in foundations.indices) {
            if (foundations[i]?.suit == suit) return i
        }
        // Otherwise first empty foundation
        for (i in foundations.indices) {
            if (foundations[i] == null) return i
        }
        return 0
    }

    fun stateSignature(): String {
        val f = foundations.joinToString(",") { it?.shortLabel() ?: "_" }
        val w = wasteCard?.shortLabel() ?: "_"
        val s = if (hasStock) "1" else "0"
        val cols = columns.joinToString("|") { col ->
            "${col.hiddenCount}:" + col.cards.joinToString(",") { it.shortLabel() }
        }
        return "F[$f]W[$w/$wasteFan]S[$s]T[$cols]"
    }

    fun summary(): String {
        val colsStr = columns.mapIndexed { i, col ->
            val top = col.topCard?.shortLabel() ?: "-"
            "${i + 1}:$top"
        }.joinToString(" ")
        val w = wasteCard?.shortLabel() ?: "-"
        return "W:$w | $colsStr"
    }
}

sealed class BotMove {
    data class Tap(
        val x: Float,
        val y: Float,
        val description: String,
        val signature: String,
        /** How often to tap in a row; after tap number [recycleAt] the pile is turned over first. */
        val times: Int = 1,
        val recycleAt: Int = 0
    ) : BotMove()

    data class Drag(
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        val description: String,
        val signature: String,
        /** The game sends a tapped card to its foundation by itself, which is safer than dragging. */
        val preferTap: Boolean = false,
        /** 0 for the first try, higher when the same move did not register before. */
        val attempt: Int = 0
    ) : BotMove()

    data class Wait(val reason: String) : BotMove()
    data object GameWon : BotMove()
    data class Stuck(val reason: String) : BotMove()
}
