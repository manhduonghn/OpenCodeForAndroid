package com.opencode.android

import org.junit.Assert.assertEquals
import org.junit.Test

class DictationTextTest {

    @Test
    fun anEmptyComposerTakesTheTranscript() {
        assertEquals("xin chào", dictationText("", "  xin chào "))
    }

    @Test
    fun typedTextAndSpeechAreSeparatedByOneSpace() {
        assertEquals("sửa lỗi này giúp tôi", dictationText("sửa lỗi này", " giúp tôi"))
        assertEquals("sửa lỗi này giúp tôi", dictationText("sửa lỗi này ", "giúp tôi"))
    }

    @Test
    fun anEmptyTranscriptKeepsTheTypedText() {
        assertEquals("đang gõ", dictationText("đang gõ", "   "))
        assertEquals("đang gõ", dictationText("đang gõ", ""))
    }

    @Test
    fun aPartialResultReplacesThePreviousTail() {
        // Partial results are full transcripts of the pass, not deltas; the base is only joined once.
        assertEquals("mở tệp chính", dictationText("mở", "tệp chính"))
        assertEquals("mở tệp chính sửa dòng đầu", dictationText("mở", "tệp chính sửa dòng đầu"))
    }
}
