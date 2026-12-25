package com.zoffl.android.bot.ui.chat

import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Test

class DictationInsertionTest {
    @Test
    fun insertsAtEndAndPlacesCursorAfterDictation() {
        val result = ChatDraftPrompt("Draft", TextRange(5)).insertDictation("new words.")
        assertEquals("Draft new words.", result.text)
        assertEquals(TextRange(16), result.selection)
    }

    @Test
    fun insertsAtBeginningAndPreservesFollowingText() {
        val result = ChatDraftPrompt("world", TextRange.Zero).insertDictation("Hello")
        assertEquals("Hello world", result.text)
        assertEquals(TextRange(5), result.selection)
    }

    @Test
    fun insertsAtCursorInsteadOfAppendingToDraft() {
        val result = ChatDraftPrompt("Review carefully", TextRange(7)).insertDictation("this code")
        assertEquals("Review this code carefully", result.text)
        assertEquals(TextRange(16), result.selection)
    }

    @Test
    fun replacesSelectionInEitherDirection() {
        for (selection in listOf(TextRange(7, 10), TextRange(10, 7))) {
            val result = ChatDraftPrompt("Review old code", selection).insertDictation("new")
            assertEquals("Review new code", result.text)
            assertEquals(TextRange(10), result.selection)
        }
    }

    @Test
    fun preservesExistingWhitespaceAndPunctuation() {
        val spaced = ChatDraftPrompt("First\n", TextRange(6)).insertDictation("Second.")
        assertEquals("First\nSecond.", spaced.text)
        assertEquals(TextRange(13), spaced.selection)
        val punctuated = ChatDraftPrompt("Hello!", TextRange(5)).insertDictation("world")
        assertEquals("Hello world!", punctuated.text)
        assertEquals(TextRange(11), punctuated.selection)
    }
}
