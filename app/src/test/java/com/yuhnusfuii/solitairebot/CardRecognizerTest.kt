package com.yuhnusfuii.solitairebot

import com.yuhnusfuii.solitairebot.engine.CardRecognizer
import com.yuhnusfuii.solitairebot.engine.PixelImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Frames of the real game (1080x2400). */
class CardRecognizerTest {

    private fun signature(img: PixelImage): String {
        val b = CardRecognizer().recognize(img)
        assertFalse("unreadable: ${b.stateSignature()}", b.unreadable)
        return b.stateSignature()
    }

    @Test
    fun readsFreshDeal() = assertEquals(
        "F[_,_,_,_]W[_]S[1]T[0:A♥|1:2♠|2:9♦|3:5♥|4:3♥|5:A♠|6:8♠]",
        signature(TestImages.resource("deal.jpg"))
    )

    @Test
    fun readsFoundationAndEmptyColumn() = assertEquals(
        "F[A♥,_,_,_]W[_]S[1]T[0:|1:2♠|2:9♦|3:5♥|4:3♥|5:A♠|6:8♠]",
        signature(TestImages.resource("after_ace.jpg"))
    )

    @Test
    fun plainScreenIsNotTheGame() {
        val white = PixelImage(1080, 2400, IntArray(1080 * 2400) { -1 })
        assertFalse(CardRecognizer().recognize(white).isGameScreen)
    }
}
