package com.yuhnusfuii.solitairebot

import com.yuhnusfuii.solitairebot.engine.CardRecognizer
import com.yuhnusfuii.solitairebot.engine.PixelImage
import com.yuhnusfuii.solitairebot.model.Popup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Frames of the real game at different resolutions. */
class CardRecognizerTest {

    private fun signature(img: PixelImage): String {
        val b = CardRecognizer().recognize(img)
        assertFalse("unreadable: ${b.stateSignature()}", b.unreadable)
        return b.stateSignature()
    }

    @Test
    fun readsFreshDeal() = assertEquals(
        "F[_,_,_,_]W[_/0]S[1]T[0:A♥|1:2♠|2:9♦|3:5♥|4:3♥|5:A♠|6:8♠]",
        signature(TestImages.resource("deal.jpg"))
    )

    @Test
    fun readsFoundationAndEmptyColumn() = assertEquals(
        "F[A♥,_,_,_]W[_/0]S[1]T[0:|1:2♠|2:9♦|3:5♥|4:3♥|5:A♠|6:8♠]",
        signature(TestImages.resource("after_ace.jpg"))
    )

    @Test
    fun readsMidGameWithFannedWaste() = assertEquals(
        "F[5♥,2♠,2♦,2♣]W[8♥/3]S[1]T[0:|0:|2:9♦,8♠,7♦|2:J♣|0:5♠|4:9♣|4:Q♥,J♠]",
        signature(TestImages.resource("midgame.png"))
    )

    @Test
    fun readsLongRunsAndEmptyStock() = assertEquals(
        "F[7♥,2♠,3♦,4♣]W[10♣/3]S[0]T[0:K♣,Q♥,J♠|0:|2:9♦,8♠,7♦,6♣|1:6♠|0:5♠,4♦|4:9♣,8♥,7♣,6♦|3:Q♦,J♣,10♥]",
        signature(TestImages.resource("long_runs.png"))
    )

    @Test
    fun scorePopupOverACardIsNotTrusted() =
        // "+25" covers the jack of clubs
        assertTrue(CardRecognizer().recognize(TestImages.resource("popup.png")).unreadable)

    @Test
    fun tellsALostDealFromAnAd() {
        // From the third video, where the bot took the "no moves" window for an ad and pressed BACK
        val expected = mapOf(
            "no_moves.jpg" to Popup.NO_MOVES, "oh_no.jpg" to Popup.NO_MOVES,
            "ad_break.jpg" to Popup.DIALOG, "ad.jpg" to Popup.NONE
        )
        for ((file, popup) in expected) {
            val board = CardRecognizer().recognize(TestImages.resource(file))
            assertFalse(file, board.isGameScreen)
            assertEquals(file, popup, board.popup)
        }
        val button = CardRecognizer().recognize(TestImages.resource("oh_no.jpg")).replayButton!!
        assertEquals(288f, button.centerX, 20f)
        assertEquals(668f, button.centerY, 25f)
    }

    @Test
    fun plainScreenIsNotTheGame() {
        val white = PixelImage(1080, 2400, IntArray(1080 * 2400) { -1 })
        assertFalse(CardRecognizer().recognize(white).isGameScreen)
    }
}
