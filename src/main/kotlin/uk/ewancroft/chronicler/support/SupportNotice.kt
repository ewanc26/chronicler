package uk.ewancroft.chronicler.support

import java.io.File
import java.util.Properties

/**
 * Occasional, non-intrusive support hint. It is written to the server console
 * only, never to players.
 *
 * Rules:
 * - The first run only records when the plugin was first used; nothing is logged.
 * - Nothing is logged until 14 days after that first use.
 * - At most one line every 180 days.
 * - Set `opted_out=true` in `support-notice.properties` in the plugin's data folder to stop it.
 */
object SupportNotice {
    const val FILE_NAME = "support-notice.properties"
    const val FIRST_RUN_DELAY_S = 14L * 24 * 60 * 60
    const val REPEAT_INTERVAL_S = 180L * 24 * 60 * 60

    const val TEXT =
        "Enjoying Chronicler? Support its development: https://ko-fi.com/ewancroft · " +
            "https://github.com/sponsors/ewanc26 " +
            "(set opted_out=true in plugins/Chronicler/$FILE_NAME to hide this message)"

    data class State(val firstSeen: Long?, val lastShown: Long?, val optedOut: Boolean)

    fun parse(props: Properties): State = State(
        firstSeen = props.getProperty("first_seen")?.toLongOrNull(),
        lastShown = props.getProperty("last_shown")?.toLongOrNull(),
        optedOut = props.getProperty("opted_out")?.trim()?.lowercase() == "true",
    )

    /** Whether a hint should be logged at [nowSeconds] (Unix seconds). */
    fun isDue(state: State, nowSeconds: Long): Boolean {
        if (state.optedOut) return false
        val first = state.firstSeen ?: return false
        if (nowSeconds - first < FIRST_RUN_DELAY_S) return false
        val last = state.lastShown ?: return true
        return nowSeconds - last >= REPEAT_INTERVAL_S
    }

    /** Logs the hint through [log] if it is due. Returns true when it was logged. Never throws. */
    fun maybeLog(
        dataFolder: File,
        log: (String) -> Unit,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): Boolean {
        val file = File(dataFolder, FILE_NAME)
        val props = Properties()
        if (file.isFile) runCatching { file.reader().use { props.load(it) } }

        val state = parse(props)
        if (state.firstSeen == null) {
            save(file, props, "first_seen", nowSeconds)
            return false
        }
        if (!isDue(state, nowSeconds)) return false

        log(TEXT)
        save(file, props, "last_shown", nowSeconds)
        return true
    }

    private fun save(file: File, props: Properties, key: String, value: Long) {
        runCatching {
            file.parentFile?.mkdirs()
            props.setProperty(key, value.toString())
            file.writer().use { props.store(it, "support hint state") }
        }
    }
}
