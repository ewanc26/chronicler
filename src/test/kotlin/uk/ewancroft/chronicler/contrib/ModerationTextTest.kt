package uk.ewancroft.chronicler.contrib

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ModerationTextTest {

    @Test
    fun `the submission listing is not cut through an emoji`() {
        val line = submissionLine("1", "Letter", "Steve", "Hi", "a".repeat(79) + "\uD83D\uDE00")
        assertEquals(" [1] Letter from Steve: \"Hi\" — " + "a".repeat(79), line)
    }

    @Test
    fun `the print button label is not cut through an emoji`() {
        assertEquals("Print \"" + "a".repeat(17) + "\"", printLabel("a".repeat(17) + "\uD83D\uDE00"))
    }
}
