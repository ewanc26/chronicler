package uk.ewancroft.chronicler.news

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uk.ewancroft.chronicler.config.NewspaperConfig
import uk.ewancroft.chronicler.config.PrivacyConfig
import uk.ewancroft.chronicler.config.TrackingConfig
import uk.ewancroft.chronicler.contrib.ContributionLimits
import uk.ewancroft.chronicler.contrib.Contributions
import uk.ewancroft.chronicler.integration.MapMarkers
import uk.ewancroft.chronicler.llm.FakeLlmProvider
import uk.ewancroft.chronicler.log.LogParser
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Logger
import kotlin.test.assertEquals

class TruncationTest {

    @TempDir
    lateinit var dir: Path

    private val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
    private val logger = Logger.getLogger("test")
    private val config = NewspaperConfig(title = "Test Chronicle", author = "Tester", storiesPerSection = 5, showStatistics = true)

    /** Leaves room for only one UTF-16 unit of the emoji under a cap of [max]. */
    private fun straddling(max: Int) = "a".repeat(max - 1) + family

    private fun generate(llm: FakeLlmProvider?, type: EventType, details: Map<String, String>): Newspaper {
        val store = EventStore(dir.resolve("events.json"))
        store.record(ChronicleEvent(type, System.currentTimeMillis(), "Steve", "u", "world", details))
        return NewspaperGenerator(store, config, llm, llm != null, logger,
            privacyConfig = PrivacyConfig(false, true, true, emptySet())).generate(1, 0, System.currentTimeMillis())
    }

    @Test
    fun `chat read from a log is not cut through an emoji`() {
        Files.write(dir.resolve("latest.log"), listOf("[12:00:00] [Server thread/INFO]: <Steve> ${straddling(200)}"))
        val tracking = TrackingConfig(
            deaths = true, kills = true, pvp = true, advancements = true,
            blocks = true, exploration = true, social = true, economy = true,
            chat = true, crafting = true, fishing = true, sleep = true,
            portals = true, entities = true, explosions = true, weather = true,
            raids = true, teleport = true, consumption = true, projectiles = true,
            vehicles = true, misc = true,
        )
        val events = LogParser(dir, tracking, logger, storeChatText = true).parse()
        assertEquals("a".repeat(199), events.single().details["message"])
    }

    @Test
    fun `death messages given to the article generator are not cut through an emoji`() {
        val llm = FakeLlmProvider()
        generate(llm, EventType.DEATH, mapOf("message" to straddling(100)))
        val line = llm.capturedEventSummaries.flatMap { it.lines() }.first { it.startsWith("- 1x: ") }
        assertEquals("- 1x: ${"a".repeat(99)} (Steve)", line)
    }

    @Test
    fun `sign text given to the article generator is not cut through an emoji`() {
        val llm = FakeLlmProvider()
        generate(llm, EventType.SIGN_EDIT, mapOf("text" to straddling(50)))
        val line = llm.capturedEventSummaries.flatMap { it.lines() }.first { it.startsWith("- Steve: ") }
        assertEquals("- Steve: \"${"a".repeat(49)}\"", line)
    }

    @Test
    fun `a generated headline is not cut through an emoji`() {
        val paper = generate(FakeLlmProvider(headline = straddling(60)), EventType.DEATH, mapOf("message" to "Steve fell"))
        val headlines = paper.sections.flatMap { it.stories }.map { it.headline }
        assertEquals("a".repeat(59), headlines.first { it.startsWith("aaa") })
    }

    @Test
    fun `a long advancement name is not cut through an emoji`() {
        val name = "a".repeat(36) + family
        val paper = generate(null, EventType.ADVANCEMENT, mapOf("advancement" to "x/y", "displayName" to name))
        val headline = paper.sections.single { it.title == "Achievements" }.stories.single().headline
        assertEquals("a".repeat(36) + "...", headline)
    }

    @Test
    fun `map popups are not cut through an emoji`() {
        val details = mapOf("message" to "Steve fell", "x" to "1", "y" to "64", "z" to "2")
        val llm = FakeLlmProvider(body = straddling(280))
        val popups = MapMarkers.located(generate(llm, EventType.DEATH, details), null).map { it.detailHtml }
        assertEquals(true, popups.isNotEmpty())
        popups.filter { "aaa" in it }.also { assertEquals(true, it.isNotEmpty()) }
            .forEach { assertEquals(true, it.endsWith("<br>" + "a".repeat(279))) }
    }

    @Test
    fun `poll text is not cut through an emoji`() {
        val contributions = Contributions(dir.resolve("contributions.json"), ContributionLimits(requireApproval = false)).apply { load() }
        contributions.createPoll(straddling(120), listOf(straddling(40), "No"))
        val poll = contributions.poll()!!
        assertEquals("a".repeat(119), poll.question)
        assertEquals("a".repeat(39), poll.options.first())
    }
}
