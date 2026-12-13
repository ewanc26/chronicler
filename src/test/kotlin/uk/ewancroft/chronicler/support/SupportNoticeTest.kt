package uk.ewancroft.chronicler.support

import java.io.File
import java.nio.file.Files
import java.util.Properties
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class SupportNoticeTest {
    private val day = 24L * 60 * 60

    @Test
    fun `due rules follow the delay and repeat interval`() {
        assertFalse(SupportNotice.isDue(SupportNotice.State(null, null, false), 1000 * day))
        assertFalse(SupportNotice.isDue(SupportNotice.State(0, null, false), 13 * day))
        assertTrue(SupportNotice.isDue(SupportNotice.State(0, null, false), 14 * day))
        assertFalse(SupportNotice.isDue(SupportNotice.State(0, 20 * day, false), 199 * day))
        assertTrue(SupportNotice.isDue(SupportNotice.State(0, 20 * day, false), 200 * day))
        assertFalse(SupportNotice.isDue(SupportNotice.State(0, null, true), 1000 * day))
    }

    @Test
    fun `state parses opt-out and ignores junk`() {
        val props = Properties().apply {
            setProperty("first_seen", "5")
            setProperty("last_shown", "not-a-number")
            setProperty("opted_out", " TRUE ")
        }
        assertEquals(SupportNotice.State(5, null, true), SupportNotice.parse(props))
    }

    @Test
    fun `first run records only, then logs once due and waits for the interval`() {
        val dir = Files.createTempDirectory("support-notice-test").toFile()
        val lines = mutableListOf<String>()
        val file = File(dir, SupportNotice.FILE_NAME)

        assertFalse(SupportNotice.maybeLog(dir, lines::add, 0))
        assertTrue(file.isFile)
        assertTrue(lines.isEmpty())

        assertTrue(SupportNotice.maybeLog(dir, lines::add, 14 * day))
        assertEquals(1, lines.size)
        assertTrue(lines.single().contains("ko-fi.com/ewancroft"))

        assertFalse(SupportNotice.maybeLog(dir, lines::add, 100 * day))
        assertEquals(1, lines.size)
        dir.deleteRecursively()
    }

    @Test
    fun `opt-out file stops the hint`() {
        val dir = Files.createTempDirectory("support-notice-optout").toFile()
        File(dir, SupportNotice.FILE_NAME).writeText("first_seen=0\nopted_out=true\n")
        val lines = mutableListOf<String>()
        assertFalse(SupportNotice.maybeLog(dir, lines::add, 400 * day))
        assertTrue(lines.isEmpty())
        dir.deleteRecursively()
    }
}
