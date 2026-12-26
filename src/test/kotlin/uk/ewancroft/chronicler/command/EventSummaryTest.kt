package uk.ewancroft.chronicler.command

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class EventSummaryTest {

    private val emoji = "\uD83D\uDE00"

    @Test
    fun `a long value is not cut through an emoji`() {
        assertEquals("text=" + "a".repeat(59), eventSummary(mapOf("text" to "a".repeat(59) + emoji)))
    }

    @Test
    fun `a long line is not cut through an emoji`() {
        // Three entries and their separators take 192, so the emoji straddles unit 200.
        val details = listOf("a", "b", "c").associateWith { "x".repeat(60) } + ("d" to "yyyyy$emoji")
        val line = eventSummary(details)
        assertEquals(199, line.length)
        assertEquals("d=yyyyy", line.substringAfterLast(", "))
    }
}
