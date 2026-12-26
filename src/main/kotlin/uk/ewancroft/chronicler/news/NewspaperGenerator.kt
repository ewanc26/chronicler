package uk.ewancroft.chronicler.news

import uk.ewancroft.chronicler.config.NewspaperConfig
import uk.ewancroft.chronicler.config.PrivacyConfig
import uk.ewancroft.chronicler.llm.ArticleResult
import uk.ewancroft.chronicler.llm.LlmProvider
import uk.ewancroft.chronicler.util.cut
import java.util.logging.Logger

class NewspaperGenerator(
    private val store: EventStore,
    private val newspaperConfig: NewspaperConfig,
    private val llmProvider: LlmProvider?,
    private val llmEnabled: Boolean,
    private val logger: Logger,
    private val llmSystemPrompt: String = "",
    private val privacyConfig: PrivacyConfig = PrivacyConfig(false, false, false, emptySet()),
    /**
     * Checked once at the start of each issue (on the async generation thread)
     * so a provider that comes online after startup is picked up, and one that
     * goes away falls back to template copy without a request per section.
     */
    private val llmAvailability: (() -> Boolean)? = null,
    /** Reader contributions (letters, classifieds, poll results) to print alongside the news. */
    private val contributions: () -> List<NewspaperSection> = { emptyList() },
) {
    private val maxStories = newspaperConfig.storiesPerSection

    @Volatile
    private var llmActive = llmEnabled && llmProvider != null

    fun generate(issueNumber: Int, fromTime: Long, toTime: Long): Newspaper {
        val events = store.eventsSince(fromTime)
            .asSequence()
            .filter { it.timestamp <= toTime }
            .filterNot { it.playerName.lowercase() in privacyConfig.excludedPlayers }
            .filterNot { it.type == EventType.MESSAGE_SENT && !privacyConfig.includePrivateMessages }
            .map(::redactEvent)
            .toList()
        logger.info("Generating issue #$issueNumber from ${events.size} events ($fromTime to $toTime).")
        if (llmEnabled && llmProvider != null && llmAvailability != null) {
            llmActive = try {
                llmAvailability.invoke()
            } catch (_: Exception) {
                false
            }
            if (!llmActive) logger.warning("${llmProvider.name()} is not reachable; issue #$issueNumber will use template copy.")
        }
        val sections = mutableListOf<NewspaperSection>()

        sections.addAll(generateHeadlines(events))
        sections.addAll(generateObituaries(events))
        sections.addAll(generateAchievements(events))
        sections.addAll(generateHuntingGrounds(events))
        sections.addAll(generateExplorationAndBuilding(events))
        sections.addAll(generateEconomyAndTrading(events))
        sections.addAll(generateSocial(events))
        sections.addAll(generateBreakingNews(events))
        sections.addAll(generateCraftingAndEnchanting(events))
        sections.addAll(generateFarmingAndTaming(events))
        sections.addAll(generateTravelAndTransport(events))
        sections.addAll(generateWorldEvents(events))
        sections.addAll(generateCommunityLife(events))
        sections.addAll(generateAdventures(events))
        sections.addAll(generateCivicAffairs(events))
        sections.addAll(generateRisingStars(events))
        sections.addAll(generateMarketReport(events))
        sections.addAll(generateVotes(events))
        sections.addAll(runCatching(contributions).getOrElse {
            logger.warning("Could not collect reader contributions: ${it.message}"); emptyList()
        })
        if (newspaperConfig.showStatistics) {
            sections.add(generateStatistics(events))
        }

        // Give stories a place on the map from their first located event. Coordinates only
        // survive redaction when privacy.include-coordinates is on.
        val located = sections.map { section -> section.copy(stories = section.stories.map { story -> locate(story, events) }) }
        sections.clear(); sections.addAll(located)

        val order = newspaperConfig.sectionOrder.mapIndexed { index, title -> title.lowercase() to index }.toMap()
        val structuredSections = sections.map { section ->
            section.copy(stories = section.stories.map(::structureStory).sortedByDescending(::importanceScore))
        }.sortedWith(compareBy({ order[it.title.lowercase()] ?: Int.MAX_VALUE }, { it.title }))
        logger.info("Generated issue #$issueNumber with ${structuredSections.size} sections and ${structuredSections.sumOf { it.stories.size }} stories.")
        return Newspaper(issueNumber, fromTime, toTime, structuredSections)
    }

    private fun counted(count: Int, one: String, many: String = "${one}s") = "$count ${if (count == 1) one else many}"

    private fun generateHeadlines(events: List<ChronicleEvent>): List<NewspaperSection> {
        val deathEvents = events.filter { it.type == EventType.DEATH }
        val pvpEvents = events.filter { it.type == EventType.PVP_KILL }
        val advEvents = events.filter { it.type == EventType.ADVANCEMENT }
        val endEvents = events.filter { it.type == EventType.END_ENTER }

        val summary = buildString {
            if (deathEvents.isNotEmpty()) {
                appendLine("Deaths (${deathEvents.size} total):")
                deathEvents.groupBy { it.details["message"] ?: "died" }.entries.take(5).forEach { (msg, evs) ->
                    appendLine("- ${evs.size}x: ${msg.cut(100)} (${evs.map { it.playerName }.distinct().joinToString(", ")})")
                }
                appendLine()
            }
            if (pvpEvents.isNotEmpty()) {
                appendLine("PvP kills (${pvpEvents.size} total):")
                pvpEvents.groupBy { it.details["killer"] ?: "unknown" }.entries.take(5).forEach { (killer, evs) ->
                    appendLine("- $killer killed ${evs.size} player(s)")
                }
                appendLine()
            }
            if (advEvents.isNotEmpty()) {
                appendLine("Notable advancements (${advEvents.size} total):")
                advEvents.groupBy { it.details["displayName"] ?: "unknown" }.entries.take(3).forEach { (adv, evs) ->
                    appendLine("- \"$adv\" earned by ${evs.size} player(s)")
                }
            }
            if (endEvents.isNotEmpty()) {
                appendLine()
                appendLine("${endEvents.size} player(s) entered The End for the first time!")
            }
        }

        val stories = generateArticles("Headlines", summary, events, maxStories = 3) ?: run {
            val s = mutableListOf<Story>()
            if (deathEvents.isEmpty() && pvpEvents.isEmpty() && advEvents.isEmpty() && endEvents.isEmpty()) {
                s.add(Story("Quiet Days", "No major events to report.", emptyList(), null))
            }
            if (deathEvents.isNotEmpty()) {
                s.add(Story("Casualties", "${counted(deathEvents.size, "death recorded", "deaths recorded")} this cycle.", emptyList(), EventType.DEATH))
            }
            if (pvpEvents.isNotEmpty()) {
                val top = pvpEvents.groupBy { it.details["killer"] ?: "unknown" }.maxByOrNull { it.value.size }
                if (top != null) s.add(Story("PvP Report", "${top.key} leads with ${counted(top.value.size, "kill")}.", listOf(top.key), EventType.PVP_KILL))
            }
            if (endEvents.isNotEmpty()) {
                val players = endEvents.map { it.playerName }.distinct()
                s.add(Story("Into The End", "${players.size} brave explorer(s) ventured into the End.", players, EventType.END_ENTER))
            }
            s.take(maxStories)
        }

        return listOf(NewspaperSection("Headlines", stories))
    }

    private fun generateObituaries(events: List<ChronicleEvent>): List<NewspaperSection> {
        val deathEvents = events.filter { it.type == EventType.DEATH }
        if (deathEvents.isEmpty()) return emptyList()

        val summary = buildString {
            appendLine("Obituary report — ${deathEvents.size} deaths:")
            deathEvents.groupBy { it.playerName }.entries.sortedByDescending { it.value.size }.take(5).forEach { (player, deaths) ->
                val causes = deaths.map { it.details["message"] ?: "died" }.distinct()
                appendLine("- $player: ${deaths.size} deaths (causes: ${causes.take(3).joinToString(", ")}${if (causes.size > 3) "..." else ""})")
            }
        }

        val stories = generateArticles("Obituaries", summary, deathEvents, maxStories = 5) ?: run {
            deathEvents.groupBy { it.playerName }.entries
                .sortedByDescending { it.value.size }
                .take(maxStories)
                .map { (player, deaths) ->
                    val cause = deaths.last().details["message"] ?: "died"
                    Story("$player — ${counted(deaths.size, "death")}", "Last seen: $cause", listOf(player), EventType.DEATH)
                }
        }

        return listOf(NewspaperSection("Obituaries", stories))
    }

    private fun generateAchievements(events: List<ChronicleEvent>): List<NewspaperSection> {
        val advEvents = events.filter { it.type == EventType.ADVANCEMENT }
        if (advEvents.isEmpty()) return emptyList()

        val summary = buildString {
            appendLine("Achievements unlocked (${advEvents.size} total):")
            advEvents.groupBy { it.details["displayName"] ?: it.details["advancement"] ?: "unknown" }.entries.take(5).forEach { (adv, evs) ->
                appendLine("- \"$adv\" — ${evs.map { it.playerName }.distinct().joinToString(", ")}")
            }
        }

        val stories = generateArticles("Achievements", summary, advEvents, maxStories = 5) ?: run {
            advEvents.distinctBy { it.details["advancement"] }.take(maxStories).map { event ->
                val displayName = event.details["displayName"] ?: event.details["advancement"] ?: "unknown"
                val count = advEvents.count { it.details["advancement"] == event.details["advancement"] }
                Story(
                    if (displayName.length > 40) displayName.cut(37) + "..." else displayName,
                    "Achieved by $count player(s). First: ${event.playerName}",
                    listOf(event.playerName),
                    EventType.ADVANCEMENT,
                )
            }
        }

        return listOf(NewspaperSection("Achievements", stories))
    }

    private fun generateHuntingGrounds(events: List<ChronicleEvent>): List<NewspaperSection> {
        val pvpEvents = events.filter { it.type == EventType.PVP_KILL }
        val killEvents = events.filter { it.type == EventType.KILL }
        if (pvpEvents.isEmpty() && killEvents.isEmpty()) return emptyList()

        val summary = buildString {
            if (killEvents.isNotEmpty()) {
                appendLine("Mob kills (${killEvents.size} total):")
                killEvents.groupBy { it.playerName }.entries.sortedByDescending { it.value.size }.take(3).forEach { (player, kills) ->
                    val fav = kills.groupBy { it.details["entity"] ?: "unknown" }.maxByOrNull { it.value.size }
                    appendLine("- $player: ${kills.size} kills (favourite prey: ${fav?.key ?: "various"})")
                }
                appendLine()
            }
            if (pvpEvents.isNotEmpty()) {
                appendLine("Player kills (${pvpEvents.size} total):")
                pvpEvents.groupBy { it.details["killer"] ?: "unknown" }.entries.sortedByDescending { it.value.size }.take(3).forEach { (killer, kills) ->
                    appendLine("- $killer: ${kills.size} player kills")
                }
            }
        }

        val stories = generateArticles("Hunting Grounds", summary, killEvents + pvpEvents, maxStories = 5) ?: run {
            val s = mutableListOf<Story>()
            val byKiller = killEvents.groupBy { it.playerName }
            val topHunter = byKiller.maxByOrNull { it.value.size }
            if (topHunter != null) {
                val fav = topHunter.value.groupBy { it.details["entity"] ?: "unknown" }.maxByOrNull { it.value.size }
                s.add(Story("Top Hunter: ${topHunter.key}", "${counted(topHunter.value.size, "kill")} this cycle. Favourite: ${fav?.key ?: "various"}", listOf(topHunter.key), EventType.KILL))
            }
            if (pvpEvents.isNotEmpty()) {
                val top = pvpEvents.groupBy { it.details["killer"] ?: "unknown" }.maxByOrNull { it.value.size }
                if (top != null) s.add(Story("PvP Leader: ${top.key}", "${counted(top.value.size, "player kill")}", listOf(top.key), EventType.PVP_KILL))
            }
            s.take(maxStories)
        }

        return listOf(NewspaperSection("Hunting Grounds", stories))
    }

    private fun generateExplorationAndBuilding(events: List<ChronicleEvent>): List<NewspaperSection> {
        val biomeEvents = events.filter { it.type == EventType.BIOME_DISCOVERY }
        val placeEvents = events.filter { it.type == EventType.BLOCK_PLACE }
        val breakEvents = events.filter { it.type == EventType.BLOCK_BREAK }
        val oreEvents = events.filter { it.type == EventType.ORE_DISCOVERY }
        if (biomeEvents.isEmpty() && placeEvents.isEmpty() && oreEvents.isEmpty()) return emptyList()

        val summary = buildString {
            if (biomeEvents.isNotEmpty()) {
                appendLine("New biome discoveries (${biomeEvents.size} total):")
                biomeEvents.groupBy { it.playerName }.entries.sortedByDescending { it.value.size }.take(3).forEach { (player, disc) ->
                    val biomes = disc.mapNotNull { it.details["biome"] }.distinct()
                    appendLine("- $player discovered ${biomes.size} new biome(s): ${biomes.take(3).joinToString(", ")}${if (biomes.size > 3) "..." else ""}")
                }
                appendLine()
            }
            if (placeEvents.isNotEmpty()) {
                appendLine("Building activity (${placeEvents.size} blocks placed, ${breakEvents.size} broken):")
                placeEvents.groupBy { it.playerName }.entries.sortedByDescending { it.value.size }.take(3).forEach { (player, places) ->
                    val fav = places.groupBy { it.details["block"] ?: "unknown" }.maxByOrNull { it.value.size }
                    appendLine("- $player placed ${places.size} blocks (favourite: ${fav?.key ?: "various"})")
                }
            }
            if (oreEvents.isNotEmpty()) {
                appendLine()
                appendLine("New ore discoveries (${oreEvents.size} total):")
                oreEvents.groupBy { it.playerName }.entries.take(3).forEach { (player, ores) ->
                    val types = ores.mapNotNull { it.details["ore"] }.distinct()
                    appendLine("- $player discovered: ${types.joinToString(", ")}")
                }
            }
        }

        val stories = generateArticles("Exploration & Building", summary, biomeEvents + placeEvents + oreEvents, maxStories = 5) ?: run {
            val s = mutableListOf<Story>()
            if (biomeEvents.isNotEmpty()) {
                val top = biomeEvents.groupBy { it.playerName }.maxByOrNull { it.value.size }
                if (top != null) s.add(Story("Explorer: ${top.key}", "Discovered ${top.value.size} new biome(s)", listOf(top.key), EventType.BIOME_DISCOVERY))
            }
            if (oreEvents.isNotEmpty()) {
                val top = oreEvents.groupBy { it.playerName }.maxByOrNull { it.value.size }
                if (top != null) {
                    val types = top.value.mapNotNull { it.details["ore"] }.distinct()
                    s.add(Story("Prospector: ${top.key}", "Discovered ${types.size} ore type(s): ${types.joinToString(", ")}", listOf(top.key), EventType.ORE_DISCOVERY))
                }
            }
            if (placeEvents.isNotEmpty()) {
                val top = placeEvents.groupBy { it.playerName }.maxByOrNull { it.value.size }
                if (top != null) s.add(Story("Builder: ${top.key}", "Placed ${counted(top.value.size, "block")}", listOf(top.key), EventType.BLOCK_PLACE))
            }
            s.take(maxStories)
        }

        return listOf(NewspaperSection("Exploration & Building", stories))
    }

    private fun generateEconomyAndTrading(events: List<ChronicleEvent>): List<NewspaperSection> {
        val tradeEvents = events.filter { it.type == EventType.TRADE }
        if (tradeEvents.isEmpty()) return emptyList()

        val summary = buildString {
            appendLine("Economic activity (${tradeEvents.size} transactions):")
            tradeEvents.groupBy { it.playerName }.entries.sortedByDescending { it.value.size }.take(3).forEach { (player, trades) ->
                val total = trades.mapNotNull { it.details["amount"]?.toDoubleOrNull() }.sum()
                appendLine("- $player: ${trades.size} transactions (total: ${String.format("%.2f", total)})")
            }
        }

        val stories = generateArticles("Economy & Trading", summary, tradeEvents, maxStories = 3) ?: run {
            val s = mutableListOf<Story>()
            val byPlayer = tradeEvents.groupBy { it.playerName }
            val topTrader = byPlayer.maxByOrNull { it.value.size }
            if (topTrader != null) {
                val total = topTrader.value.mapNotNull { it.details["amount"]?.toDoubleOrNull() }.sum()
                s.add(Story("Top Trader: ${topTrader.key}", "${counted(topTrader.value.size, "transaction")} (total: ${String.format("%.2f", total)})", listOf(topTrader.key), EventType.TRADE))
            }
            val totals = tradeEvents.mapNotNull { it.details["amount"]?.toDoubleOrNull() }
            if (totals.isNotEmpty()) {
                s.add(Story("Market Activity", "${counted(tradeEvents.size, "transaction")} totalling ${String.format("%.2f", totals.sum())}", emptyList(), EventType.TRADE))
            }
            s.take(maxStories)
        }

        return listOf(NewspaperSection("Economy & Trading", stories))
    }

    private fun generateSocial(events: List<ChronicleEvent>): List<NewspaperSection> {
        val msgEvents = events.filter { it.type == EventType.MESSAGE_SENT }
        if (msgEvents.isEmpty()) return emptyList()

        val totalMessages = msgEvents.size
        val byPlayer = msgEvents.groupBy { it.playerName }
        val topChatter = byPlayer.maxByOrNull { it.value.size }

        val stories = mutableListOf<Story>()
        stories.add(Story("Messages Sent", "${counted(totalMessages, "private message was", "private messages were")} sent this cycle.", emptyList(), EventType.MESSAGE_SENT))
        if (topChatter != null) {
            stories.add(Story("Most Social: ${topChatter.key}", "${counted(topChatter.value.size, "private message sent", "private messages sent")}.", listOf(topChatter.key), EventType.MESSAGE_SENT))
        }

        return listOf(NewspaperSection("Social", stories.take(maxStories)))
    }

    // Integrations (Towny, Lands, mcMMO, LuckPerms, QuickShop, NuVotifier)

    private fun generateCivicAffairs(events: List<ChronicleEvent>): List<NewspaperSection> {
        val civic = setOf(EventType.TOWN_FOUNDED, EventType.TOWN_FALLEN, EventType.TOWN_JOINED, EventType.NATION_FOUNDED,
            EventType.NATION_FALLEN, EventType.NATION_JOINED, EventType.WAR_DECLARED, EventType.WAR_ENDED)
        // Founding a town also "adds" its mayor as a resident; that is not news twice over.
        val founded = events.filter { it.type == EventType.TOWN_FOUNDED }.map { it.playerName to it.details["town"] }.toSet()
        val civicEvents = events.filter { it.type in civic }
            .filterNot { it.type == EventType.TOWN_JOINED && (it.playerName to it.details["town"]) in founded }
        if (civicEvents.isEmpty()) return emptyList()
        fun d(e: ChronicleEvent, k: String) = e.details[k] ?: "unknown"
        val summary = civicEvents.joinToString("\n") { e ->
            when (e.type) {
                EventType.TOWN_FOUNDED -> "- ${e.playerName} founded the town of ${d(e, "town")}"
                EventType.TOWN_FALLEN -> "- The town of ${d(e, "town")} fell (${d(e, "reason")})"
                EventType.TOWN_JOINED -> "- ${e.playerName} became a resident of ${d(e, "town")}"
                EventType.NATION_FOUNDED -> "- ${e.playerName} proclaimed the nation of ${d(e, "nation")}"
                EventType.NATION_FALLEN -> "- The nation of ${d(e, "nation")} was dissolved"
                EventType.NATION_JOINED -> "- ${d(e, "town")} joined the nation of ${d(e, "nation")}"
                EventType.WAR_DECLARED -> "- ${d(e, "attacker")} declared war on ${d(e, "defender")}"
                else -> "- ${d(e, "winner")} prevailed over ${d(e, "loser")}"
            }
        }
        val stories = generateArticles("Civic Affairs", summary, civicEvents, maxStories = 4) ?: run {
            val s = mutableListOf<Story>()
            civicEvents.filter { it.type == EventType.WAR_DECLARED }.forEach { e ->
                s += Story("War: ${d(e, "attacker")} Marches on ${d(e, "defender")}", "${d(e, "attacker")} declared war on ${d(e, "defender")}. Residents on both sides are advised to shore up their walls.", listOf(e.playerName), EventType.WAR_DECLARED)
            }
            civicEvents.filter { it.type == EventType.WAR_ENDED }.forEach { e ->
                s += Story("${d(e, "winner")} Victorious", "The war between ${d(e, "winner")} and ${d(e, "loser")} is over, with ${d(e, "winner")} prevailing.", emptyList(), EventType.WAR_ENDED)
            }
            civicEvents.filter { it.type == EventType.TOWN_FOUNDED || it.type == EventType.NATION_FOUNDED }.forEach { e ->
                val (kind, name) = if (e.type == EventType.TOWN_FOUNDED) "town" to d(e, "town") else "nation" to d(e, "nation")
                s += Story("New ${kind.replaceFirstChar { it.uppercase() }}: $name", "${e.playerName} founded the $kind of $name this week.", listOf(e.playerName), e.type)
            }
            civicEvents.filter { it.type == EventType.TOWN_FALLEN || it.type == EventType.NATION_FALLEN }.forEach { e ->
                val name = e.details["town"] ?: d(e, "nation")
                s += Story("The End of $name", "$name is no more.", emptyList(), e.type)
            }
            val joins = civicEvents.filter { it.type == EventType.TOWN_JOINED || it.type == EventType.NATION_JOINED }
            if (joins.isNotEmpty()) {
                s += Story("Changing Allegiances", joins.joinToString("; ") { e ->
                    if (e.type == EventType.TOWN_JOINED) "${e.playerName} moved to ${d(e, "town")}" else "${d(e, "town")} joined ${d(e, "nation")}"
                } + ".", joins.map { it.playerName }.distinct(), EventType.TOWN_JOINED)
            }
            s.take(maxStories)
        }
        return listOf(NewspaperSection("Civic Affairs", stories))
    }

    private fun generateRisingStars(events: List<ChronicleEvent>): List<NewspaperSection> {
        val skills = events.filter { it.type == EventType.SKILL_MILESTONE }
        val ranks = events.filter { it.type == EventType.RANK_UP }
        if (skills.isEmpty() && ranks.isEmpty()) return emptyList()
        val summary = (skills.map { "- ${it.playerName} reached ${it.details["skill"]} level ${it.details["level"]}" } +
            ranks.map { "- ${it.playerName} was promoted to ${it.details["rank"]}" }).joinToString("\n")
        val stories = generateArticles("Rising Stars", summary, skills + ranks, maxStories = 4) ?: run {
            val s = mutableListOf<Story>()
            skills.sortedByDescending { it.details["level"]?.toIntOrNull() ?: 0 }.take(3).forEach { e ->
                s += Story("${e.playerName} Masters ${e.details["skill"]}", "${e.playerName} reached level ${e.details["level"]} in ${e.details["skill"]}.", listOf(e.playerName), EventType.SKILL_MILESTONE)
            }
            if (ranks.isNotEmpty()) {
                s += Story("Promotions", ranks.joinToString("; ") { "${it.playerName} to ${it.details["rank"]}" } + ".", ranks.map { it.playerName }.distinct(), EventType.RANK_UP)
            }
            s.take(maxStories)
        }
        return listOf(NewspaperSection("Rising Stars", stories))
    }

    private fun generateMarketReport(events: List<ChronicleEvent>): List<NewspaperSection> {
        val sales = events.filter { it.type == EventType.SHOP_SALE }
        if (sales.isEmpty()) return emptyList()
        val total = sales.sumOf { it.details["total"]?.toDoubleOrNull() ?: 0.0 }
        val byItem = sales.groupBy { it.details["item"] ?: "goods" }
            .mapValues { (_, list) -> list.sumOf { it.details["amount"]?.toIntOrNull() ?: 0 } to list.sumOf { it.details["total"]?.toDoubleOrNull() ?: 0.0 } }
            .entries.sortedByDescending { it.value.second }
        val busiest = sales.groupBy { it.details["owner"] ?: "unknown" }.maxByOrNull { it.value.size }
        fun pretty(item: String) = item.replace('_', ' ')
        val summary = buildString {
            appendLine("Shop trading: ${sales.size} sales worth ${"%.2f".format(total)} in total.")
            byItem.take(5).forEach { (item, v) -> appendLine("- ${pretty(item)}: ${v.first} traded for ${"%.2f".format(v.second)} (about ${"%.2f".format(if (v.first == 0) 0.0 else v.second / v.first)} each)") }
            busiest?.let { appendLine("- Busiest shop: ${it.key} with ${it.value.size} sales") }
        }
        val stories = generateArticles("Market Report", summary, sales, maxStories = 3) ?: run {
            val s = mutableListOf<Story>()
            s += Story("Trading Floor: ${counted(sales.size, "Sale")}", "Shops changed hands ${counted(sales.size, "time")}, worth ${"%.2f".format(total)} in all. " +
                byItem.take(3).joinToString(" ") { (item, v) -> "${pretty(item).replaceFirstChar { it.uppercase() }} went for about ${"%.2f".format(if (v.first == 0) 0.0 else v.second / v.first)} each (${v.first} traded)." },
                sales.flatMap { listOfNotNull(it.playerName, it.details["owner"]) }.distinct().take(6), EventType.SHOP_SALE)
            busiest?.let { s += Story("Busiest Shop: ${it.key}", "${it.key}'s shop made ${counted(it.value.size, "sale")} this cycle.", listOf(it.key), EventType.SHOP_SALE) }
            s.take(maxStories)
        }
        return listOf(NewspaperSection("Market Report", stories))
    }

    private fun generateVotes(events: List<ChronicleEvent>): List<NewspaperSection> {
        val votes = events.filter { it.type == EventType.VOTE }
        if (votes.isEmpty()) return emptyList()
        val top = votes.groupBy { it.playerName }.entries.sortedByDescending { it.value.size }.take(5)
        val body = "Readers cast ${votes.size} vote${if (votes.size == 1) "" else "s"} for the server this cycle. " +
            "Most loyal: " + top.joinToString(", ") { "${it.key} (${it.value.size})" } + "."
        return listOf(NewspaperSection("Votes", listOf(Story("Thank You, Voters", body, top.map { it.key }, EventType.VOTE))))
    }

    private fun generateBreakingNews(events: List<ChronicleEvent>): List<NewspaperSection> {
        val endEvents = events.filter { it.type == EventType.END_ENTER }
        if (endEvents.isEmpty()) return emptyList()

        val players = endEvents.map { it.playerName }.distinct()
        val stories = listOf(
            Story(
                "Breaking: Adventurers Reach The End",
                "In a monumental achievement, ${players.size} player(s) ventured into The End dimension for the first time. The expedition was led by ${players.firstOrNull() ?: "unknown"}.",
                players,
                EventType.END_ENTER,
            )
        )

        return listOf(NewspaperSection("Breaking News", stories))
    }

    private fun generateCraftingAndEnchanting(events: List<ChronicleEvent>): List<NewspaperSection> {
        val craftEvents = events.filter { it.type == EventType.CRAFT }
        val enchantEvents = events.filter { it.type == EventType.ENCHANT }
        val furnaceEvents = events.filter { it.type == EventType.FURNACE_EXTRACT }
        if (craftEvents.isEmpty() && enchantEvents.isEmpty() && furnaceEvents.isEmpty()) return emptyList()

        val summary = buildString {
            if (craftEvents.isNotEmpty()) {
                appendLine("Items crafted (${craftEvents.size} total):")
                craftEvents.groupBy { it.details["item"] ?: "unknown" }.entries.sortedByDescending { it.value.size }.take(5).forEach { (item, evs) ->
                    appendLine("- $item: ${evs.size}x by ${evs.map { it.playerName }.distinct().joinToString(", ")}")
                }
                appendLine()
            }
            if (enchantEvents.isNotEmpty()) {
                appendLine("Enchantments (${enchantEvents.size} total):")
                enchantEvents.groupBy { it.details["item"] ?: "unknown" }.entries.take(5).forEach { (item, evs) ->
                    appendLine("- $item enchanted ${evs.size}x (cost: ${evs.mapNotNull { it.details["level"] }.joinToString(", ")})")
                }
                appendLine()
            }
            if (furnaceEvents.isNotEmpty()) {
                appendLine("Furnace output (${furnaceEvents.size} extracts):")
                furnaceEvents.groupBy { it.details["item"] ?: "unknown" }.entries.sortedByDescending { it.value.size }.take(3).forEach { (item, evs) ->
                    val total = evs.mapNotNull { it.details["amount"]?.toIntOrNull() }.sum()
                    appendLine("- $item: $total units by ${evs.map { it.playerName }.distinct().joinToString(", ")}")
                }
            }
        }

        val stories = generateArticles("Crafting & Enchanting", summary, craftEvents + enchantEvents + furnaceEvents, maxStories = 5) ?: run {
            val s = mutableListOf<Story>()
            if (craftEvents.isNotEmpty()) {
                val top = craftEvents.groupBy { it.playerName }.maxByOrNull { it.value.size }
                if (top != null) s.add(Story("Master Crafter: ${top.key}", "${counted(top.value.size, "item crafted", "items crafted")}", listOf(top.key), EventType.CRAFT))
            }
            if (enchantEvents.isNotEmpty()) {
                s.add(Story("Enchanting Report", "${counted(enchantEvents.size, "enchantment performed", "enchantments performed")}", enchantEvents.map { it.playerName }.distinct(), EventType.ENCHANT))
            }
            if (furnaceEvents.isNotEmpty()) {
                val top = furnaceEvents.groupBy { it.playerName }.maxByOrNull { it.value.size }
                if (top != null) s.add(Story("Industrialist: ${top.key}", "${counted(top.value.size, "furnace extract")}", listOf(top.key), EventType.FURNACE_EXTRACT))
            }
            s.take(maxStories)
        }

        return listOf(NewspaperSection("Crafting & Enchanting", stories))
    }

    private fun generateFarmingAndTaming(events: List<ChronicleEvent>): List<NewspaperSection> {
        val fishEvents = events.filter { it.type == EventType.FISH }
        val tameEvents = events.filter { it.type == EventType.TAME }
        val breedEvents = events.filter { it.type == EventType.BREED }
        val shearEvents = events.filter { it.type == EventType.SHEAR }
        val dyeEvents = events.filter { it.type == EventType.SHEEP_DYE }
        if (fishEvents.isEmpty() && tameEvents.isEmpty() && breedEvents.isEmpty() && shearEvents.isEmpty() && dyeEvents.isEmpty()) return emptyList()

        val summary = buildString {
            if (fishEvents.isNotEmpty()) {
                appendLine("Fishing (${fishEvents.size} catches):")
                fishEvents.groupBy { it.playerName }.entries.sortedByDescending { it.value.size }.take(3).forEach { (player, catches) ->
                    val types = catches.mapNotNull { it.details["caught"] }.distinct()
                    appendLine("- $player: ${catches.size} catches (${types.take(3).joinToString(", ")})")
                }
                appendLine()
            }
            if (tameEvents.isNotEmpty()) {
                appendLine("Taming (${tameEvents.size} animals tamed):")
                tameEvents.groupBy { it.details["entity"] ?: "unknown" }.entries.take(3).forEach { (entity, evs) ->
                    appendLine("- $entity: tamed by ${evs.map { it.playerName }.distinct().joinToString(", ")}")
                }
                appendLine()
            }
            if (breedEvents.isNotEmpty()) {
                appendLine("Breeding (${breedEvents.size} animals bred):")
                breedEvents.groupBy { it.details["entity"] ?: "unknown" }.entries.take(3).forEach { (entity, evs) ->
                    appendLine("- $entity: ${evs.size}x by ${evs.map { it.playerName }.distinct().joinToString(", ")}")
                }
                appendLine()
            }
            if (shearEvents.isNotEmpty()) {
                appendLine("Shearing (${shearEvents.size} animals sheared)")
            }
            if (dyeEvents.isNotEmpty()) {
                appendLine("Sheep dyed (${dyeEvents.size} times):")
                dyeEvents.groupBy { it.details["colour"] ?: "unknown" }.entries.take(3).forEach { (colour, evs) ->
                    appendLine("- $colour: ${evs.size}x")
                }
            }
        }

        val stories = generateArticles("Farming & Taming", summary, fishEvents + tameEvents + breedEvents + shearEvents + dyeEvents, maxStories = 5) ?: run {
            val s = mutableListOf<Story>()
            if (fishEvents.isNotEmpty()) {
                val top = fishEvents.groupBy { it.playerName }.maxByOrNull { it.value.size }
                if (top != null) s.add(Story("Angler: ${top.key}", "${counted(top.value.size, "fish caught", "fish caught")}", listOf(top.key), EventType.FISH))
            }
            if (tameEvents.isNotEmpty()) {
                s.add(Story("Animal Tamer", "${counted(tameEvents.size, "animal tamed", "animals tamed")}", tameEvents.map { it.playerName }.distinct(), EventType.TAME))
            }
            if (breedEvents.isNotEmpty()) {
                s.add(Story("Breeding Report", "${counted(breedEvents.size, "animal bred", "animals bred")}", breedEvents.map { it.playerName }.distinct(), EventType.BREED))
            }
            if (shearEvents.isNotEmpty()) {
                s.add(Story("Wool Harvest", "${counted(shearEvents.size, "animal sheared", "animals sheared")}", shearEvents.map { it.playerName }.distinct(), EventType.SHEAR))
            }
            s.take(maxStories)
        }

        return listOf(NewspaperSection("Farming & Taming", stories))
    }

    private fun generateTravelAndTransport(events: List<ChronicleEvent>): List<NewspaperSection> {
        val portalEvents = events.filter { it.type == EventType.PORTAL }
        val teleportEvents = events.filter { it.type == EventType.TELEPORT }
        val vehicleEvents = events.filter { it.type == EventType.VEHICLE_RIDE }
        if (portalEvents.isEmpty() && teleportEvents.isEmpty() && vehicleEvents.isEmpty()) return emptyList()

        val summary = buildString {
            if (portalEvents.isNotEmpty()) {
                appendLine("Portal usage (${portalEvents.size} trips):")
                portalEvents.groupBy { it.details["to"] ?: "unknown" }.entries.take(3).forEach { (dest, evs) ->
                    appendLine("- To $dest: ${evs.size}x by ${evs.map { it.playerName }.distinct().joinToString(", ")}")
                }
                appendLine()
            }
            if (teleportEvents.isNotEmpty()) {
                appendLine("Teleports (${teleportEvents.size} total):")
                teleportEvents.groupBy { it.details["cause"] ?: "unknown" }.entries.sortedByDescending { it.value.size }.take(3).forEach { (cause, evs) ->
                    appendLine("- $cause: ${evs.size}x by ${evs.map { it.playerName }.distinct().joinToString(", ")}")
                }
                appendLine()
            }
            if (vehicleEvents.isNotEmpty()) {
                appendLine("Vehicles (${vehicleEvents.size} rides):")
                vehicleEvents.groupBy { it.details["vehicle"] ?: "unknown" }.entries.take(3).forEach { (vehicle, evs) ->
                    appendLine("- $vehicle: ${evs.size}x by ${evs.map { it.playerName }.distinct().joinToString(", ")}")
                }
            }
        }

        val stories = generateArticles("Travel & Transport", summary, portalEvents + teleportEvents + vehicleEvents, maxStories = 5) ?: run {
            val s = mutableListOf<Story>()
            if (portalEvents.isNotEmpty()) {
                s.add(Story("Portal Traffic", "${counted(portalEvents.size, "portal trip")}", portalEvents.map { it.playerName }.distinct(), EventType.PORTAL))
            }
            if (teleportEvents.isNotEmpty()) {
                val top = teleportEvents.groupBy { it.playerName }.maxByOrNull { it.value.size }
                if (top != null) s.add(Story("Frequent Teleporter: ${top.key}", "${counted(top.value.size, "teleport")}", listOf(top.key), EventType.TELEPORT))
            }
            if (vehicleEvents.isNotEmpty()) {
                s.add(Story("Transport Report", "${counted(vehicleEvents.size, "vehicle ride")}", vehicleEvents.map { it.playerName }.distinct(), EventType.VEHICLE_RIDE))
            }
            s.take(maxStories)
        }

        return listOf(NewspaperSection("Travel & Transport", stories))
    }

    private fun generateWorldEvents(events: List<ChronicleEvent>): List<NewspaperSection> {
        val explosionEvents = events.filter { it.type == EventType.EXPLOSION }
        val lightningEvents = events.filter { it.type == EventType.LIGHTNING }
        val weatherEvents = events.filter { it.type == EventType.WEATHER }
        val thunderEvents = events.filter { it.type == EventType.THUNDER }
        val raidEvents = events.filter { it.type == EventType.RAID }
        val growEvents = events.filter { it.type == EventType.STRUCTURE_GROW }
        if (explosionEvents.isEmpty() && lightningEvents.isEmpty() && weatherEvents.isEmpty() && thunderEvents.isEmpty() && raidEvents.isEmpty() && growEvents.isEmpty()) return emptyList()

        val summary = buildString {
            if (explosionEvents.isNotEmpty()) {
                appendLine("Explosions (${explosionEvents.size} total):")
                explosionEvents.groupBy { it.details["source"] ?: "unknown" }.entries.sortedByDescending { it.value.size }.take(3).forEach { (source, evs) ->
                    val blocks = evs.mapNotNull { it.details["blocks"]?.toIntOrNull() }.sum()
                    appendLine("- $source: ${evs.size} explosions, $blocks blocks destroyed")
                }
                appendLine()
            }
            if (lightningEvents.isNotEmpty()) {
                appendLine("Lightning strikes: ${lightningEvents.size}")
                appendLine()
            }
            if (weatherEvents.isNotEmpty() || thunderEvents.isNotEmpty()) {
                appendLine("Weather changes: ${weatherEvents.size + thunderEvents.size}")
                appendLine()
            }
            if (raidEvents.isNotEmpty()) {
                appendLine("Raids triggered: ${raidEvents.size}")
                raidEvents.take(3).forEach { ev ->
                    appendLine("- by ${ev.playerName} at ${ev.details["location"]}")
                }
                appendLine()
            }
            if (growEvents.isNotEmpty()) {
                appendLine("Structures grown: ${growEvents.size}")
            }
        }

        val stories = generateArticles("World Events", summary, explosionEvents + lightningEvents + weatherEvents + thunderEvents + raidEvents + growEvents, maxStories = 5) ?: run {
            val s = mutableListOf<Story>()
            if (explosionEvents.isNotEmpty()) {
                val totalBlocks = explosionEvents.mapNotNull { it.details["blocks"]?.toIntOrNull() }.sum()
                s.add(Story("Explosions", "${counted(explosionEvents.size, "explosion")} destroyed ${counted(totalBlocks, "block")}", emptyList(), EventType.EXPLOSION))
            }
            if (lightningEvents.isNotEmpty()) {
                s.add(Story("Storm Activity", "${counted(lightningEvents.size, "lightning strike recorded", "lightning strikes recorded")}", emptyList(), EventType.LIGHTNING))
            }
            if (raidEvents.isNotEmpty()) {
                s.add(Story("Raid Alert", "${counted(raidEvents.size, "raid triggered", "raids triggered")} by ${raidEvents.map { it.playerName }.distinct().joinToString(", ")}", raidEvents.map { it.playerName }.distinct(), EventType.RAID))
            }
            s.take(maxStories)
        }

        return listOf(NewspaperSection("World Events", stories))
    }

    private fun generateCommunityLife(events: List<ChronicleEvent>): List<NewspaperSection> {
        val chatEvents = events.filter { it.type == EventType.CHAT }
        val sleepEvents = events.filter { it.type == EventType.SLEEP }
        val consumeEvents = events.filter { it.type == EventType.ITEM_CONSUME }
        val breakEvents = events.filter { it.type == EventType.ITEM_BREAK }
        val signEvents = events.filter { it.type == EventType.SIGN_EDIT }
        val respawnEvents = events.filter { it.type == EventType.RESPAWN }
        val kickEvents = events.filter { it.type == EventType.KICK }
        val gamemodeEvents = events.filter { it.type == EventType.GAMEMODE }
        if (chatEvents.isEmpty() && sleepEvents.isEmpty() && consumeEvents.isEmpty() && breakEvents.isEmpty() && signEvents.isEmpty() && respawnEvents.isEmpty() && kickEvents.isEmpty() && gamemodeEvents.isEmpty()) return emptyList()

        val summary = buildString {
            if (chatEvents.isNotEmpty()) {
                appendLine("Chat activity (${chatEvents.size} messages):")
                chatEvents.groupBy { it.playerName }.entries.sortedByDescending { it.value.size }.take(3).forEach { (player, msgs) ->
                    appendLine("- $player: ${msgs.size} messages")
                }
                appendLine()
            }
            if (sleepEvents.isNotEmpty()) {
                appendLine("Sleep (${sleepEvents.size} times):")
                sleepEvents.groupBy { it.playerName }.entries.take(3).forEach { (player, evs) ->
                    appendLine("- $player slept ${evs.size}x")
                }
                appendLine()
            }
            if (consumeEvents.isNotEmpty()) {
                appendLine("Consumption (${consumeEvents.size} items):")
                consumeEvents.groupBy { it.details["item"] ?: "unknown" }.entries.sortedByDescending { it.value.size }.take(3).forEach { (item, evs) ->
                    appendLine("- $item: ${evs.size}x")
                }
                appendLine()
            }
            if (breakEvents.isNotEmpty()) {
                appendLine("Tools broken (${breakEvents.size}):")
                breakEvents.groupBy { it.details["item"] ?: "unknown" }.entries.take(3).forEach { (item, evs) ->
                    appendLine("- $item: ${evs.size}x by ${evs.map { it.playerName }.distinct().joinToString(", ")}")
                }
                appendLine()
            }
            if (signEvents.isNotEmpty()) {
                appendLine("Signs edited: ${signEvents.size}")
                signEvents.take(3).forEach { ev ->
                    appendLine("- ${ev.playerName}: \"${ev.details["text"]?.cut(50)}\"")
                }
                appendLine()
            }
            if (respawnEvents.isNotEmpty()) {
                appendLine("Respawns: ${respawnEvents.size}")
                appendLine()
            }
            if (kickEvents.isNotEmpty()) {
                appendLine("Kicks: ${kickEvents.size}")
                kickEvents.take(3).forEach { ev ->
                    appendLine("- ${ev.playerName}: ${ev.details["reason"]}")
                }
                appendLine()
            }
            if (gamemodeEvents.isNotEmpty()) {
                appendLine("Game mode changes: ${gamemodeEvents.size}")
                gamemodeEvents.take(3).forEach { ev ->
                    appendLine("- ${ev.playerName}: ${ev.details["from"]} → ${ev.details["to"]}")
                }
            }
        }

        val stories = generateArticles("Community Life", summary, chatEvents + sleepEvents + consumeEvents + breakEvents + signEvents + respawnEvents + kickEvents + gamemodeEvents, maxStories = 5) ?: run {
            val s = mutableListOf<Story>()
            if (chatEvents.isNotEmpty()) {
                val top = chatEvents.groupBy { it.playerName }.maxByOrNull { it.value.size }
                if (top != null) s.add(Story("Chattiest: ${top.key}", "${counted(top.value.size, "message sent", "messages sent")}", listOf(top.key), EventType.CHAT))
            }
            if (sleepEvents.isNotEmpty()) {
                s.add(Story("Restful Nights", "${counted(sleepEvents.size, "bed entry recorded", "bed entries recorded")}", sleepEvents.map { it.playerName }.distinct(), EventType.SLEEP))
            }
            if (consumeEvents.isNotEmpty()) {
                s.add(Story("Dining Report", "${counted(consumeEvents.size, "item consumed", "items consumed")}", consumeEvents.map { it.playerName }.distinct(), EventType.ITEM_CONSUME))
            }
            if (breakEvents.isNotEmpty()) {
                s.add(Story("Tool Casualties", "${counted(breakEvents.size, "tool broken", "tools broken")}", breakEvents.map { it.playerName }.distinct(), EventType.ITEM_BREAK))
            }
            if (signEvents.isNotEmpty()) {
                s.add(Story("Sign Posts", "${counted(signEvents.size, "sign written", "signs written")}", signEvents.map { it.playerName }.distinct(), EventType.SIGN_EDIT))
            }
            s.take(maxStories)
        }

        return listOf(NewspaperSection("Community Life", stories))
    }

    private fun generateAdventures(events: List<ChronicleEvent>): List<NewspaperSection> {
        val projectileEvents = events.filter { it.type == EventType.PROJECTILE_LAUNCH }
        val potionEvents = events.filter { it.type == EventType.POTION_THROW }
        val fireworkEvents = events.filter { it.type == EventType.FIREWORK }
        val riptideEvents = events.filter { it.type == EventType.RIPTIDE }
        val flightEvents = events.filter { it.type == EventType.FLIGHT_TOGGLE }
        val glideEvents = events.filter { it.type == EventType.GLIDE_TOGGLE }
        val eggEvents = events.filter { it.type == EventType.EGG_THROW }
        val bucketEvents = events.filter { it.type == EventType.BUCKET }
        val hangingBreakEvents = events.filter { it.type == EventType.HANGING_BREAK }
        val hangingPlaceEvents = events.filter { it.type == EventType.HANGING_PLACE }
        val transformEvents = events.filter { it.type == EventType.ENTITY_TRANSFORM }
        val slimeEvents = events.filter { it.type == EventType.SLIME_SPLIT }
        val pigZapEvents = events.filter { it.type == EventType.PIG_ZAP }
        val creeperEvents = events.filter { it.type == EventType.CREEPER_POWER }
        val allAdventure = projectileEvents + potionEvents + fireworkEvents + riptideEvents + flightEvents + glideEvents + eggEvents + bucketEvents + hangingBreakEvents + hangingPlaceEvents + transformEvents + slimeEvents + pigZapEvents + creeperEvents
        if (allAdventure.isEmpty()) return emptyList()

        val summary = buildString {
            if (projectileEvents.isNotEmpty()) {
                appendLine("Projectiles launched (${projectileEvents.size}):")
                projectileEvents.groupBy { it.details["projectile"] ?: "unknown" }.entries.sortedByDescending { it.value.size }.take(3).forEach { (proj, evs) ->
                    appendLine("- $proj: ${evs.size}x by ${evs.map { it.playerName }.distinct().joinToString(", ")}")
                }
                appendLine()
            }
            if (potionEvents.isNotEmpty()) {
                appendLine("Potions thrown: ${potionEvents.size}")
                appendLine()
            }
            if (fireworkEvents.isNotEmpty()) {
                appendLine("Fireworks: ${fireworkEvents.size}")
                appendLine()
            }
            if (riptideEvents.isNotEmpty()) {
                appendLine("Riptide uses: ${riptideEvents.size}")
                appendLine()
            }
            if (flightEvents.isNotEmpty()) {
                appendLine("Flight toggles: ${flightEvents.size}")
                appendLine()
            }
            if (glideEvents.isNotEmpty()) {
                appendLine("Elytra glides: ${glideEvents.size}")
                appendLine()
            }
            if (eggEvents.isNotEmpty()) {
                appendLine("Eggs thrown: ${eggEvents.size}")
                appendLine()
            }
            if (bucketEvents.isNotEmpty()) {
                appendLine("Bucket usage (${bucketEvents.size}):")
                bucketEvents.groupBy { it.details["action"] ?: "unknown" }.entries.take(2).forEach { (action, evs) ->
                    appendLine("- $action: ${evs.size}x")
                }
                appendLine()
            }
            if (hangingBreakEvents.isNotEmpty() || hangingPlaceEvents.isNotEmpty()) {
                appendLine("Hanging entities: ${hangingPlaceEvents.size} placed, ${hangingBreakEvents.size} broken")
                appendLine()
            }
            if (transformEvents.isNotEmpty()) {
                appendLine("Entity transforms (${transformEvents.size}):")
                transformEvents.groupBy { Pair(it.details["from"] ?: "unknown", it.details["to"] ?: "unknown") }.entries.take(3).forEach { (key, evs) ->
                    val (from, to) = key
                    appendLine("- $from → $to: ${evs.size}x")
                }
                appendLine()
            }
            if (slimeEvents.isNotEmpty()) {
                appendLine("Slime splits: ${slimeEvents.size}")
                appendLine()
            }
            if (pigZapEvents.isNotEmpty()) {
                appendLine("Pigs zapped by lightning: ${pigZapEvents.size}")
                appendLine()
            }
            if (creeperEvents.isNotEmpty()) {
                appendLine("Creepers charged: ${creeperEvents.size}")
            }
        }

        val stories = generateArticles("Adventures", summary, allAdventure, maxStories = 5) ?: run {
            val s = mutableListOf<Story>()
            if (projectileEvents.isNotEmpty()) {
                val top = projectileEvents.groupBy { it.playerName }.maxByOrNull { it.value.size }
                if (top != null) s.add(Story("Marksman: ${top.key}", "${counted(top.value.size, "projectile launched", "projectiles launched")}", listOf(top.key), EventType.PROJECTILE_LAUNCH))
            }
            if (fireworkEvents.isNotEmpty()) {
                s.add(Story("Fireworks Display", "${counted(fireworkEvents.size, "firework launched", "fireworks launched")}", fireworkEvents.map { it.playerName }.distinct(), EventType.FIREWORK))
            }
            if (glideEvents.isNotEmpty()) {
                s.add(Story("Elytra Flights", "${counted(glideEvents.size, "glide toggle")}", glideEvents.map { it.playerName }.distinct(), EventType.GLIDE_TOGGLE))
            }
            if (transformEvents.isNotEmpty()) {
                s.add(Story("Entity Transforms", "${counted(transformEvents.size, "entity transformed", "entities transformed")}", emptyList(), EventType.ENTITY_TRANSFORM))
            }
            if (bucketEvents.isNotEmpty()) {
                s.add(Story("Bucket Activity", "${counted(bucketEvents.size, "bucket operation")}", bucketEvents.map { it.playerName }.distinct(), EventType.BUCKET))
            }
            s.take(maxStories)
        }

        return listOf(NewspaperSection("Adventures", stories))
    }

    private fun generateStatistics(events: List<ChronicleEvent>): NewspaperSection {
        val stats = mutableListOf<Story>()
        // System-generated events (weather, explosions, entity transforms, etc.) are recorded
        // with a blank playerUuid and a sentinel playerName (e.g. "world", "nature", "unknown").
        // Only count events with a real player attached as "active players".
        val allPlayers = events.filter { it.playerUuid.isNotBlank() }.map { it.playerName }.distinct()
        stats.add(Story("Active Players", "${allPlayers.size} unique player(s) this cycle", allPlayers, null))
        stats.add(Story("Total Events", "${counted(events.size, "event recorded", "events recorded")}", emptyList(), null))
        val joinCount = events.count { it.type == EventType.PLAYER_JOIN }
        if (joinCount > 0) stats.add(Story("Logins", "${counted(joinCount, "total login")}", emptyList(), null))
        EventType.entries.forEach { type ->
            val count = events.count { it.type == type }
            if (count > 0) {
                stats.add(Story(type.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }, "${counted(count, "event")}", emptyList(), type))
            }
        }
        return NewspaperSection("Statistics", stats)
    }

    private fun generateArticles(
        sectionTitle: String,
        summary: String,
        events: List<ChronicleEvent>,
        maxStories: Int,
    ): List<Story>? {
        if (!llmActive || llmProvider == null || summary.isBlank()) return null

        val systemPrompt = llmSystemPrompt
            .replace("{series_title}", newspaperConfig.title)
            .replace("{server_name}", newspaperConfig.serverName.ifBlank { "this server" })
            .replace("{tone}", newspaperConfig.tone)
            .replace("{maxArticleCharacters}", newspaperConfig.maxArticleCharacters.toString())

        return try {
            logger.fine("Requesting LLM article for section '$sectionTitle' from ${events.size} events.")
            val result = llmProvider.generate(systemPrompt, sectionTitle, summary)
            if (result != null) {
                val players = events.map { it.playerName }.distinct()
                val types = events.map { it.type }.distinct()
                listOf(Story(result.headline, result.body, players, types.firstOrNull()))
            } else {
                logger.warning("LLM returned no usable article for '$sectionTitle'; using template copy.")
                null
            }
        } catch (e: Exception) {
            logger.warning("LLM article generation failed for '$sectionTitle': ${e.message}; using template copy.")
            null
        }
    }

    private fun locate(story: Story, events: List<ChronicleEvent>): Story {
        if (story.location != null || story.eventType == null || story.players.isEmpty()) return story
        val event = events.firstOrNull { e ->
            e.type == story.eventType && e.playerName in story.players &&
                e.details["x"]?.toIntOrNull() != null && e.details["z"]?.toIntOrNull() != null
        } ?: return story
        return story.copy(location = StoryLocation(event.world, event.details["x"]!!.toInt(), event.details["z"]!!.toInt(), event.details["y"]?.toIntOrNull()))
    }

    private fun structureStory(story: Story): Story {
        val headline = story.headline.trim().replace(Regex("[\\r\\n]+"), " ").cut(60).ifBlank { "News Brief" }
        val body = story.body.trim().replace(Regex("\\s+"), " ").ifBlank { "No further details were available at press time." }
        val completeBody = if (body.last() in ".!?") body else "$body."
        // Reader contributions keep their own credit ("A letter from ...").
        val credit = if (story.sourceId != null) story.byline else newspaperConfig.byline
        return story.copy(headline = headline, body = completeBody, byline = credit)
    }

    private fun redactEvent(event: ChronicleEvent): ChronicleEvent {
        // Only free text written by players counts as an excerpt; system text
        // such as death messages shares the "message" key but must survive.
        val playerAuthored = event.type in PLAYER_AUTHORED_TEXT
        val details = event.details.filterKeys { key ->
            val normalized = key.lowercase()
            (privacyConfig.includeChatExcerpts || !playerAuthored || normalized !in setOf("text", "message", "chat")) &&
                (privacyConfig.includeCoordinates || normalized !in setOf("x", "y", "z", "coordinates", "location"))
        }
        return event.copy(details = details)
    }

    private fun importanceScore(story: Story): Int = when (story.eventType) {
        EventType.END_ENTER, EventType.FIRST_JOIN, EventType.FIRST_DEATH, EventType.RAID -> 100
        EventType.ADVANCEMENT, EventType.MILESTONE, EventType.MILESTONE_PLAYTIME, EventType.MILESTONE_LOGIN_STREAK -> 80
        EventType.PVP_KILL, EventType.DEATH, EventType.EXPLOSION, EventType.LIGHTNING -> 60
        EventType.BIOME_DISCOVERY, EventType.ORE_DISCOVERY, EventType.TRADE -> 40
        else -> 20
    }

    private companion object {
        val PLAYER_AUTHORED_TEXT = setOf(EventType.CHAT, EventType.SIGN_EDIT, EventType.MESSAGE_SENT)
    }
}
