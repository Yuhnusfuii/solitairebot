package com.yuhnusfuii.solitairebot

import com.yuhnusfuii.solitairebot.engine.CardRecognizer
import com.yuhnusfuii.solitairebot.engine.DealBook
import com.yuhnusfuii.solitairebot.engine.SolitaireSolver
import com.yuhnusfuii.solitairebot.model.BoardState
import com.yuhnusfuii.solitairebot.model.BotMove
import com.yuhnusfuii.solitairebot.model.DetectedCard
import com.yuhnusfuii.solitairebot.model.PileRect
import com.yuhnusfuii.solitairebot.model.Suit
import com.yuhnusfuii.solitairebot.model.TableauColumn
import com.yuhnusfuii.solitairebot.update.AppUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SolitaireSolverTest {

    private fun dummyRect(i: Int) = PileRect(i * 100f, 100f, i * 100f + 80f, 220f)

    @Test
    fun versionCompare_works() {
        assertTrue(AppUpdater.compareVersions("1.0.1", "1.0.0") > 0)
        assertTrue(AppUpdater.compareVersions("2.0", "1.9.9") > 0)
        assertEquals(0, AppUpdater.compareVersions("1.0.0", "1.0.0"))
        assertTrue(AppUpdater.compareVersions("1.0.0", "1.1.0") < 0)
    }

    @Test
    fun solver_movesAceToFoundationFirst() {
        val aceHearts = DetectedCard(1, Suit.HEARTS, 50f, 400f, 350f, 450f)
        val twoSpades = DetectedCard(2, Suit.SPADES, 150f, 400f, 350f, 450f)
        val board = BoardState(
            foundations = List(4) { null },
            foundationRects = (0 until 4).map { dummyRect(it) },
            wasteCard = null,
            wasteRect = dummyRect(4),
            hasStock = true,
            stockRect = dummyRect(6),
            columns = listOf(
                TableauColumn(0, 0, listOf(aceHearts), dummyRect(0)),
                TableauColumn(1, 1, listOf(twoSpades), dummyRect(1)),
                TableauColumn(2, 0, emptyList(), dummyRect(2)),
                TableauColumn(3, 0, emptyList(), dummyRect(3)),
                TableauColumn(4, 0, emptyList(), dummyRect(4)),
                TableauColumn(5, 0, emptyList(), dummyRect(5)),
                TableauColumn(6, 0, emptyList(), dummyRect(6))
            ),
            screenWidth = 900,
            screenHeight = 2000
        )

        val move = SolitaireSolver().chooseNextMove(board)
        assertTrue(move is BotMove.Drag)
        assertTrue((move as BotMove.Drag).description.contains("A♥"))
    }

    @Test
    fun solver_detectsGameWon() {
        val kings = listOf(
            DetectedCard(13, Suit.HEARTS, 0f, 0f, 0f, 0f),
            DetectedCard(13, Suit.DIAMONDS, 0f, 0f, 0f, 0f),
            DetectedCard(13, Suit.SPADES, 0f, 0f, 0f, 0f),
            DetectedCard(13, Suit.CLUBS, 0f, 0f, 0f, 0f)
        )
        val board = BoardState(
            foundations = kings,
            foundationRects = (0 until 4).map { dummyRect(it) },
            wasteCard = null,
            wasteRect = dummyRect(4),
            hasStock = false,
            stockRect = dummyRect(6),
            columns = (0 until 7).map { TableauColumn(it, 0, emptyList(), dummyRect(it)) },
            screenWidth = 900,
            screenHeight = 2000
        )

        val move = SolitaireSolver().chooseNextMove(board)
        assertTrue(move is BotMove.GameWon)
    }

    private fun aceBoard() = BoardState(
        foundations = List(4) { null },
        foundationRects = (0 until 4).map { dummyRect(it) },
        wasteCard = null,
        wasteRect = dummyRect(4),
        hasStock = true,
        stockRect = dummyRect(6),
        columns = (0 until 7).map {
            val cards = if (it == 0) listOf(DetectedCard(1, Suit.HEARTS, 50f, 400f, 350f, 450f)) else emptyList()
            TableauColumn(it, 0, cards, dummyRect(it))
        },
        screenWidth = 900,
        screenHeight = 2000
    )

    @Test
    fun solver_retriesMoveThatDidNotRegister() {
        // From the bug video: the ace sprang back and v1.3.0 then skipped it for the next 12 moves
        val solver = SolitaireSolver()
        val tries = List(4) { solver.chooseNextMove(aceBoard()) as BotMove.Drag }
        assertTrue(tries.all { it.description.contains("A♥") })
        assertEquals(listOf(0, 1, 2, 3), tries.map { it.attempt })
        // Tap first, drag as the alternative
        assertEquals(listOf(true, false, true, false), tries.map { it.preferTap })
        // ...but it does not insist forever
        assertTrue(solver.chooseNextMove(aceBoard()) is BotMove.Tap)
    }

    @Test
    fun solver_doesNotWalkPastAnAceOnTheWaste() {
        // From the third video: A♦ lay open on the waste and the bot kept drawing, twice around
        var seen = 0
        for (seed in 0 until 25) {
            val sim = KlondikeSim(seed, 3)
            val solver = SolitaireSolver(60)
            var steps = 0
            while (!sim.won && steps++ < 400) {
                val board = sim.board()
                val top = board.wasteCard
                val move = solver.chooseNextMove(board)
                if (top != null && top.rank <= 2 && board.foundationRankFor(top.suit) == top.rank - 1) {
                    seen++
                    assertTrue("deal $seed: $move with ${top.shortLabel()} open", move is BotMove.Drag || solver.solved)
                }
                if (!sim.play(move)) break
            }
        }
        assertTrue("$seen", seen > 25)
    }

    @Test
    fun solver_knowsWhatTheBoardShouldLookLikeNext() {
        var known = 0
        var moves = 0
        for (seed in 0 until 25) {
            val sim = KlondikeSim(seed, 3)
            val solver = SolitaireSolver(60)
            var steps = 0
            while (!sim.won && steps++ < 400) {
                val before = sim.board()
                val move = solver.chooseNextMove(before)
                assertFalse("nothing happened yet", solver.isExpected(before))
                if (!sim.play(move)) break
                moves++
                if (solver.isExpected(sim.board())) known++
            }
        }
        // The rest uncovers cards never seen before, which always get a second look
        assertTrue("$known of $moves", known > moves / 2)
    }

    @Test
    fun solver_doesNotBlameAMoveForAnAd() {
        val solver = SolitaireSolver()
        val tries = List(8) {
            solver.onInterrupted()
            solver.chooseNextMove(aceBoard()) as BotMove.Drag
        }
        assertTrue(tries.all { it.attempt == 0 && it.preferTap })
    }

    @Test
    fun solver_playsOnlyLegalMovesAndWins() {
        // KlondikeSim throws on any illegal move. Fixed deals, so the result is reproducible.
        val one = KlondikeSim.winRate(40, drawCount = 1) { SolitaireSolver(100)::chooseNextMove }
        assertTrue("draw-1 win rate $one", one >= 0.5)
        val three = KlondikeSim.winRate(80, drawCount = 3) { SolitaireSolver(100)::chooseNextMove }
        assertTrue("draw-3 win rate $three", three >= 0.25)
    }

    /** Plays one game to its end; [undoWorks] tells whether the game reacts to its undo button. */
    private fun play(seed: Int, solver: SolitaireSolver, undoWorks: Boolean = true): Boolean {
        val sim = KlondikeSim(seed, 3)
        var steps = 0
        while (!sim.won) {
            assertTrue("deal $seed goes on forever", steps++ < 1500)
            val move = solver.chooseNextMove(sim.board())
            val sig = (move as? BotMove.Drag)?.signature ?: (move as? BotMove.Tap)?.signature ?: break
            if (sig == "UNDO") undos++
            if (sig != "UNDO" || undoWorks) sim.play(move)
        }
        return sim.won
    }

    private var undos = 0

    @Test
    fun solver_getsBetterAtALevelItKnows() {
        val deals = 60
        val wins = IntArray(4)
        for (seed in 0 until deals) {
            var saved = ""
            for (attempt in wins.indices) {
                // A new solver each time: what it learned has to come from the saved notes
                if (play(seed, SolitaireSolver(100, book = DealBook(saved) { saved = it }))) {
                    for (i in attempt until wins.size) wins[i]++
                    break
                }
            }
        }
        assertTrue("won by attempt: ${wins.toList()} of $deals", wins[3] >= deals * 0.65 && wins[3] >= wins[0] + deals / 5)
    }

    @Test
    fun solver_survivesWrongNotes() {
        for (seed in 0 until 25) {
            var saved = ""
            play(seed, SolitaireSolver(60, book = DealBook(saved) { saved = it }))
            // Same open cards, but the pile and the lower half of the columns are noted in reverse
            val head = saved.substringBefore(':')
            val cards = saved.substringAfter(':')
            val wrong = "$head:${cards.take(28)}${cards.drop(28).reversed()}"
            play(seed, SolitaireSolver(60, book = DealBook(wrong)))
        }
        play(1, SolitaireSolver(60, book = DealBook("garbage\n3:abc\n:\n" + "1:" + "0".repeat(52))))
    }

    @Test
    fun solver_doesNotInsistOnADeadUndoButton() {
        for (seed in 0 until 25) {
            undos = 0
            play(seed, SolitaireSolver(60), undoWorks = false)
            assertTrue("$undos", undos <= 1)
        }
    }

    @Test
    fun solver_knowsWhatAScorePopupHides() {
        // 8♥ goes from the waste onto 9♣; "+25" then covers that column for a while
        val board = CardRecognizer().recognize(TestImages.resource("midgame.png"))
        val solver = SolitaireSolver()
        // Draw one card first, so that the solver knows what lies beneath the eight
        val covered = BoardState.COLUMN + 5
        var move = solver.chooseNextMove(board)
        var tries = 0
        while (move !is BotMove.Drag && tries++ < 30) move = solver.chooseNextMove(board.copy(hasStock = tries % 2 == 0))
        assertTrue("$move", (move as BotMove.Drag).description.startsWith("8♥ → 9♣"))
        // The eight is still on the waste: nothing is certain, whatever hides the column
        assertEquals(null, solver.complete(board.copy(unreadable = true, doubtful = setOf(covered))))
    }

    @Test
    fun solver_fillsInTheCoveredPile() {
        var filled = 0
        var uncovered = 0
        for (seed in 0 until 25) {
            val sim = KlondikeSim(seed, 3)
            val solver = SolitaireSolver(60)
            var steps = 0
            while (!sim.won && steps++ < 400) {
                val before = sim.board()
                val move = solver.chooseNextMove(before)
                if (!sim.play(move)) break
                val after = sim.board()
                if (move !is BotMove.Drag) continue
                val to = move.signature.substringAfter("->")
                val card = move.signature.substringAfter(':')
                val pile = if (to[0] == 'T') BoardState.COLUMN + to[1].digitToInt() else before.findFoundationIndex(Suit.entries.first { card.endsWith(it.symbol) })
                // What a popup does to the pile: a column seems shorter, a foundation empty
                val hidden = after.copy(
                    unreadable = true, doubtful = setOf(pile),
                    columns = after.columns.map { if (BoardState.COLUMN + it.index == pile) it.copy(cards = it.cards.takeLast(1)) else it },
                    foundations = after.foundations.mapIndexed { i, c -> if (i == pile) null else c }
                )
                val told = solver.complete(hidden, allowNew = true) ?: continue
                if (solver.complete(hidden) == null) uncovered++
                filled++
                assertEquals(after.columns.map { c -> c.cards.map { it.shortLabel() } }, told.columns.map { c -> c.cards.map { it.shortLabel() } })
                assertEquals(Suit.entries.map(after::foundationRankFor), Suit.entries.map(told::foundationRankFor))
                assertFalse(told.unreadable)
                // As long as the card has not left its place, it must not claim anything
                assertEquals(null, solver.complete(before.copy(unreadable = true, doubtful = setOf(pile)), allowNew = true))
            }
        }
        assertTrue("$filled $uncovered", filled > 300 && uncovered > 100)
    }

    @Test
    fun solver_fillsInTheCoveredOldPlace() {
        var filled = 0
        for (seed in 0 until 12) {
            var saved = ""
            repeat(2) {
                val sim = KlondikeSim(seed, 3)
                val solver = SolitaireSolver(60, book = DealBook(saved) { saved = it })
                var steps = 0
                while (!sim.won && steps++ < 400) {
                    val before = sim.board()
                    val move = solver.chooseNextMove(before)
                    if (!sim.play(move)) break
                    if (move !is BotMove.Drag || move.signature[0] != 'T') continue
                    val after = sim.board()
                    val pile = move.signature[1].digitToInt()
                    fun hide(b: BoardState) = b.copy(
                        unreadable = true, doubtful = setOf(BoardState.COLUMN + pile),
                        columns = b.columns.map { if (it.index == pile) it.copy(cards = emptyList()) else it }
                    )
                    assertEquals("nothing arrived yet", null, solver.complete(hide(before), allowNew = true))
                    val told = solver.complete(hide(after), allowNew = true) ?: continue
                    filled++
                    assertEquals(after.columns.map { c -> c.hiddenCount to c.cards.map { it.shortLabel() } }, told.columns.map { c -> c.hiddenCount to c.cards.map { it.shortLabel() } })
                    // Its new place is covered too: the card may still be under way
                    val to = move.signature.substringAfter("->")
                    if (to[0] == 'T') assertEquals(null, solver.complete(hide(after).copy(doubtful = setOf(BoardState.COLUMN + pile, BoardState.COLUMN + to[1].digitToInt())), allowNew = true))
                }
            }
        }
        assertTrue("$filled", filled > 200)
    }

    @Test
    fun solver_copesWithSwallowedTaps() {
        for (seed in 0 until 25) {
            var saved = ""
            repeat(2) {
                val sim = KlondikeSim(seed, 3)
                val solver = SolitaireSolver(60, book = DealBook(saved) { saved = it })
                var steps = 0
                while (!sim.won) {
                    assertTrue("deal $seed goes on forever", steps++ < 1500)
                    val move = solver.chooseNextMove(sim.board())
                    // In every row of quick taps the game misses one
                    if (!sim.play(if (move is BotMove.Tap && move.times > 1) move.copy(times = move.times - 1) else move)) break
                }
            }
        }
    }

    @Test
    fun solver_noticesThatTheLevelStartedAgain() {
        val solver = SolitaireSolver(60)
        play(3, solver)
        val before = solver.attemptNumber
        solver.chooseNextMove(KlondikeSim(3, 3).board())
        assertEquals(before + 1, solver.attemptNumber)
    }

    @Test
    fun solver_playsOnWhereTheOldOneGaveUp() {
        // From the second video: v1.4.0 claimed there was no move left, with 8♥ ready for 9♣
        val board = CardRecognizer().recognize(TestImages.resource("midgame.png"))
        val solver = SolitaireSolver()
        // It may look through the stock first, but has to come back for the card
        var next = board
        repeat(30) { i ->
            val move = solver.chooseNextMove(next)
            assertFalse("$move", move is BotMove.Stuck)
            if (move is BotMove.Drag) {
                assertTrue("$move", move.preferTap && move.description.startsWith("8♥ → 9♣"))
                return
            }
            // A pile of other cards that fit nowhere, then the eight again
            val other = DetectedCard(12, if (i % 2 == 0) Suit.SPADES else Suit.CLUBS, 700f, 475f, 390f, 560f)
            next = if (i % 9 == 8) board else board.copy(wasteCard = other)
        }
        fail("never played 8♥")
    }
}
