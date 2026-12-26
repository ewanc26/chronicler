package uk.ewancroft.chronicler.news

import org.junit.jupiter.api.Test
import java.text.BreakIterator
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MinecraftFontTest {

    @Test
    fun `a very long word is not broken inside an emoji or accented letter`() {
        val units = listOf("\uD83D\uDE00", "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67", "e\u0301")
        for (unit in units) {
            val word = "a" + unit.repeat(40)
            val boundaries = BreakIterator.getCharacterInstance().apply { setText(word) }
            for (width in 40..114) {
                val lines = MinecraftFont.wrap(word, width)
                assertEquals(word, lines.joinToString(""))
                var end = 0
                for (line in lines) {
                    end += line.length
                    assertTrue(end == word.length || boundaries.isBoundary(end), "width $width split $unit")
                }
            }
        }
    }
}
