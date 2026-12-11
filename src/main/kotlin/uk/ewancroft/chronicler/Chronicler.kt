package uk.ewancroft.chronicler

import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import org.bstats.bukkit.Metrics
import org.bukkit.Bukkit
import org.bukkit.NamespacedKey
import org.bukkit.command.Command
import org.bukkit.event.HandlerList
import org.bukkit.permissions.Permission
import org.bukkit.permissions.PermissionDefault
import org.bukkit.entity.Player
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.java.JavaPlugin
import uk.ewancroft.chronicler.support.SupportNotice
import uk.ewancroft.chronicler.command.ChroniclerCommand
import uk.ewancroft.chronicler.command.ChroniclerExpansion
import uk.ewancroft.chronicler.config.Messages
import uk.ewancroft.chronicler.config.PluginConfig
import uk.ewancroft.chronicler.llm.AnthropicProvider
import uk.ewancroft.chronicler.llm.LlmHealth
import uk.ewancroft.chronicler.llm.LlmProvider
import uk.ewancroft.chronicler.llm.LMStudioProvider
import uk.ewancroft.chronicler.llm.OllamaProvider
import uk.ewancroft.chronicler.llm.OpenAiProvider
import uk.ewancroft.chronicler.llm.CoCoreProvider
import uk.ewancroft.chronicler.news.ArchiveStore
import uk.ewancroft.chronicler.news.BookRenderer
import uk.ewancroft.chronicler.news.EventStore
import uk.ewancroft.chronicler.news.Newspaper
import uk.ewancroft.chronicler.newsstand.Newsstands
import uk.ewancroft.chronicler.publish.DiscordPublisher
import uk.ewancroft.chronicler.publish.StandardSitePublisher
import uk.ewancroft.chronicler.integration.DiscordSrvHook
import uk.ewancroft.chronicler.integration.MapMarkers
import uk.ewancroft.chronicler.integration.NewsHooks
import uk.ewancroft.chronicler.integration.PlanData
import uk.ewancroft.chronicler.integration.PlanExtension
import uk.ewancroft.chronicler.integration.hook
import uk.ewancroft.chronicler.news.NewspaperGenerator
import uk.ewancroft.chronicler.news.Portraits
import uk.ewancroft.chronicler.news.PrintShop
import uk.ewancroft.chronicler.news.ChronicleEvent
import uk.ewancroft.chronicler.news.EventType
import uk.ewancroft.chronicler.news.WebRenderer
import uk.ewancroft.chronicler.contrib.ContributionCommands
import uk.ewancroft.chronicler.contrib.ContributionScreens
import uk.ewancroft.chronicler.contrib.Contributions
import uk.ewancroft.chronicler.integration.BedrockContributions
import uk.ewancroft.chronicler.integration.ClientSupport
import uk.ewancroft.chronicler.reader.NewspaperReader
import uk.ewancroft.chronicler.reader.ReaderListener
import uk.ewancroft.chronicler.reader.ResourcePackService
import uk.ewancroft.chronicler.task.HeadlineTicker
import uk.ewancroft.chronicler.task.PublicationTask
import uk.ewancroft.chronicler.tracker.ActivityTracker
import uk.ewancroft.chronicler.tracker.BreakingNewsTracker
import uk.ewancroft.chronicler.tracker.BuildTracker
import uk.ewancroft.chronicler.tracker.CombatTracker
import uk.ewancroft.chronicler.tracker.DeathTracker
import uk.ewancroft.chronicler.tracker.EconomyTracker
import uk.ewancroft.chronicler.tracker.EntityTracker
import uk.ewancroft.chronicler.tracker.IssueRemovalListener
import uk.ewancroft.chronicler.tracker.MilestoneTracker
import uk.ewancroft.chronicler.tracker.PlayerActionTracker
import uk.ewancroft.chronicler.tracker.PrivateMessageTracker
import uk.ewancroft.chronicler.tracker.SessionStore
import uk.ewancroft.chronicler.tracker.SessionTracker
import uk.ewancroft.chronicler.tracker.SocialTracker
import uk.ewancroft.chronicler.tracker.SubscribeStore
import uk.ewancroft.chronicler.tracker.WorldTracker
import uk.ewancroft.chronicler.util.UpdateChecker
import java.io.File

class Chronicler : JavaPlugin() {

    private var state: PluginState? = null

    /** Issue numbers published this session whose printing should be announced. */
    private val announceQueue = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

    data class PluginState(
        val config: PluginConfig,
        val messages: Messages,
        val eventStore: EventStore,
        val sessionStore: SessionStore?,
        val subscribeStore: SubscribeStore,
        val archiveStore: ArchiveStore?,
        val llmProvider: LlmProvider?,
        val llmHealth: LlmHealth?,
        val generator: NewspaperGenerator,
        val bookRenderer: BookRenderer,
        val webRenderer: WebRenderer?,
        val publicationTask: PublicationTask,
        val headlineTicker: HeadlineTicker?,
        val papiExpansion: ChroniclerExpansion?,
        val economyTracker: EconomyTracker?,
        val sessionTracker: SessionTracker,
        val reader: NewspaperReader,
        val packService: ResourcePackService,
        val printShop: PrintShop,
        val newsstands: Newsstands,
        val standardSite: StandardSitePublisher,
        val discord: DiscordPublisher,
        val newsHooks: NewsHooks,
        val planExtension: Any?,
        val contributionCommands: ContributionCommands?,
        val command: ChroniclerCommand,
    )

    override fun onEnable() {
        val activationTime = System.currentTimeMillis()
        // The newspaper typesetter uses Java2D; never let it touch a display.
        if (System.getProperty("java.awt.headless") == null) System.setProperty("java.awt.headless", "true")
        saveDefaultConfig()
        SupportNotice.maybeLog(dataFolder, { logger.info(it) })
        val messagesFile = File(dataFolder, "messages.yml")
        if (!messagesFile.exists()) {
            saveResource("messages.yml", false)
        }
        registerPermissions()
        val cfg = PluginConfig(config)
        if (cfg.bStatsEnabled) {
            Metrics(this, 23467)
        }
        UpdateChecker(this, "ewanc26", "Chronicler", cfg.autoUpdateEnabled).checkAsync()
        state = buildState(activationTime)
        val s = state ?: return
        logger.info("Chronicler enabled. LLM: ${if (s.llmProvider != null) "${s.config.llm.provider} (${s.config.llm.model})" else "template mode"}. Web: ${if (s.config.web.enabled) "port ${s.config.web.port}" else "disabled"}.")
    }

    /**
     * Paper ignores plugin.yml (including its permissions section) when
     * paper-plugin.yml is present, and unregistered permissions are op-only,
     * so without this ordinary players could not use /chronicler at all.
     */
    private fun registerPermissions() {
        val defaults = listOf(
            Triple("chronicler.use", "Read the newspaper.", PermissionDefault.TRUE),
            Triple("chronicler.write", "Send letters to the editor and classified adverts.", PermissionDefault.TRUE),
            Triple("chronicler.admin", "Admin commands for Chronicler.", PermissionDefault.OP),
        )
        for ((name, description, default) in defaults) {
            if (server.pluginManager.getPermission(name) == null) {
                server.pluginManager.addPermission(Permission(name, description, default))
            }
        }
    }

    override fun onDisable() {
        teardown()
        logger.info("Chronicler disabled.")
    }

    /**
     * Stops everything [buildState] started and persists stores. Listeners are
     * unregistered so a reload does not leave stale trackers writing into
     * orphaned stores, and the web renderer is stopped so the replacement can
     * bind the same port.
     */
    private fun teardown() {
        val s = state ?: return
        state = null
        s.publicationTask.stop()
        s.webRenderer?.stop()
        s.headlineTicker?.stop()
        HandlerList.unregisterAll(this)
        s.newsHooks.close()
        // Only touch the Plan class when Plan is present, so its absence never triggers class loading.
        s.planExtension?.let { PlanExtension.unregister(it as PlanExtension) }
        s.sessionTracker.checkpointSessions(server.onlinePlayers)
        try {
            s.papiExpansion?.unregister()
        } catch (_: NoClassDefFoundError) {
        }
        s.eventStore.save()
        s.sessionStore?.save()
        s.subscribeStore.save()
    }

    private fun buildState(activationTime: Long = System.currentTimeMillis()): PluginState {
        val cfg = PluginConfig(config)
        val dataPath = dataFolder.toPath()
        val storeFile = dataPath.resolve("events.json")
        val sessionFile = dataPath.resolve("sessions.json")
        val subscribeFile = dataPath.resolve("subscriptions.json")
        val archiveDir = dataPath.resolve("archive")

        val messages = Messages(File(dataFolder, "messages.yml")).also { it.load() }

        val eventStore = EventStore(storeFile, logger).also {
            it.setMaxEvents(cfg.eventLimit)
            it.load()
        }

        val sessionStore = SessionStore(sessionFile, logger).also { it.load() }
        val subscribeStore = SubscribeStore(subscribeFile, logger).also { it.load() }
        val archiveStore = ArchiveStore(archiveDir, cfg.archiveRetention, logger).also { it.loadAll() }

        val llmProvider = if (cfg.llm.enabled) createProvider(cfg.llm) else null
        // Probing the provider is blocking network I/O, so never do it on the
        // server thread; the generator re-checks before every issue.
        val llmHealth = llmProvider?.let { provider ->
            LlmHealth(provider).also { health ->
                Bukkit.getAsyncScheduler().runNow(this) { _ ->
                    if (health.refresh()) logger.info("${provider.name()} is reachable; articles will be written by ${cfg.llm.model}.")
                    else logger.warning("${provider.name()} is not reachable. Using template mode until it is.")
                }
            }
        }

        val contributions = Contributions(dataPath.resolve("contributions.json"), cfg.contributionLimits, logger).also { it.load() }

        val generator = NewspaperGenerator(
            store = eventStore,
            newspaperConfig = cfg.newspaper,
            llmProvider = llmProvider,
            llmEnabled = cfg.llm.enabled,
            logger = logger,
            llmSystemPrompt = cfg.llm.systemPrompt,
            privacyConfig = cfg.privacy,
            llmAvailability = llmHealth?.let { health -> { health.refresh() } },
            contributions = { if (cfg.contributionsEnabled) contributions.sectionsForPrint() else emptyList() },
        )

        val bookRenderer = BookRenderer(cfg.newspaper)

        val webRenderer = if (cfg.web.enabled) {
            WebRenderer(cfg.web, cfg.newspaper, dataPath.resolve("web"), archiveStore, logger)
        } else {
            logger.info("Web view disabled.")
            null
        }

        val clients = ClientSupport(this, logger)
        val portraits = Portraits(dataPath.resolve("portraits"), logger, skinUrl = { name ->
            // Blocking Mojang profile lookup; printing always runs off the server thread.
            Bukkit.createProfile(name).takeIf { it.complete(true) }?.textures?.skin
        })
        val printShop = PrintShop(cfg, logger, portraits, onlineMode = { Bukkit.getOnlineMode() }, baseUrlFallback = {
            Bukkit.getIp().takeIf { it.isNotBlank() && cfg.web.enabled }?.let { "http://$it:${cfg.web.port}" }
        })
        val packService = ResourcePackService(this, cfg, dataPath.resolve("web"), logger, clients, printShop)
        printShop.onPrinted(packService::rebuild)
        webRenderer?.assetProvider = { path -> packService.serve(path) ?: printShop.serve(path) }

        val economyTracker = EconomyTracker(eventStore, cfg.tracking).also {
            if (it.tryHook()) logger.info("Vault economy detected.")
        }

        val trackers = mutableListOf(
            DeathTracker(eventStore, cfg.tracking),
            MilestoneTracker(eventStore, cfg.tracking),
            BuildTracker(eventStore, cfg.tracking),
            SocialTracker(eventStore, cfg.tracking),
            PrivateMessageTracker(eventStore, cfg.tracking),
            BreakingNewsTracker(eventStore, cfg),
            economyTracker,
            ActivityTracker(eventStore, cfg.tracking, storeChatText = cfg.privacy.includeChatExcerpts),
            WorldTracker(eventStore, cfg.tracking),
            EntityTracker(eventStore, cfg.tracking),
            CombatTracker(eventStore, cfg.tracking),
            PlayerActionTracker(eventStore, cfg.tracking),
        )
        val sessionTracker = SessionTracker(eventStore, sessionStore, cfg.tracking).also {
            it.resumeSessions(server.onlinePlayers)
        }
        trackers.add(sessionTracker)
        trackers.add(IssueRemovalListener(this))
        trackers.forEach { server.pluginManager.registerEvents(it, this) }

        val publicationTask = PublicationTask(
            plugin = this,
            config = cfg,
            store = eventStore,
            subscribeStore = subscribeStore,
            messages = messages,
            generator = generator,
            bookRenderer = bookRenderer,
            webRenderer = webRenderer,
            archiveStore = archiveStore,
            logger = logger,
            activationTime = activationTime,
            logsDir = dataFolder.parentFile?.parentFile?.toPath()?.resolve("logs"),
            onPublished = { issue ->
                announceQueue += issue.issueNumber
                contributions.markPrinted(issue.sections.flatMap { s -> s.stories.mapNotNull { it.sourceId } }.toSet())
            },
            onIssueReady = { issue ->
                Bukkit.getAsyncScheduler().runNow(this) { _ -> printShop.print(issue) }
            },
            onStoryWithdrawn = { sourceId -> contributions.withdraw(sourceId) },
        )
        // start() is deferred: it synchronously restores the archived issue and
        // fires an async print, which would race the printShop.onPrinted(...)
        // registrations further down (newsstands, map markers, publishers) if
        // that print landed before they were added. It is called once every
        // consumer is registered, below.

        val reader = NewspaperReader(cfg.newspaper, packService, clients, bookRenderer::renderToBook) { number ->
            if (number == null) publicationTask.getLatestNewspaper()
            else publicationTask.getLatestNewspaper()?.takeIf { it.issueNumber == number } ?: archiveStore.getIssue(number)
        }
        if (cfg.reader.newspaperMode) server.pluginManager.registerEvents(ReaderListener(reader, packService, cfg.newspaper, clients), this)

        val newsstands = Newsstands(dataPath.resolve("newsstands.json"), logger) { player ->
            if (!reader.open(player)) player.sendMessage(messages.noIssue())
        }.also {
            server.pluginManager.registerEvents(it, this)
            it.load()
        }
        printShop.onPrinted(newsstands::update)

        val mapMarkers = MapMarkers(this, logger, "${cfg.newspaper.title}: latest issue")
        if (mapMarkers.active) printShop.onPrinted { printed ->
            mapMarkers.update(printed.issue, printShop.baseUrl()?.let { "$it/issue/${printed.issue.issueNumber}" })
        }

        val standardSite = StandardSitePublisher(cfg.standardSite, cfg.newspaper, dataPath.resolve("standard-site.json"), logger, printShop::baseUrl)
        val discordSrv = server.pluginManager.getPlugin("DiscordSRV")?.takeIf { it.isEnabled }?.let(::DiscordSrvHook)
        val discord = DiscordPublisher(cfg.discord, cfg.newspaper, logger, printShop::baseUrl, discordSrv?.let { hook -> hook::send })
        // Only issues published while running are announced; restoring on start just re-prints.
        printShop.onPrinted { printed ->
            if (announceQueue.remove(printed.issue.issueNumber)) {
                standardSite.publish(printed)
                discord.publish(printed)
            }
        }
        webRenderer?.standardSite = standardSite

        val newsHooks = NewsHooks(this, eventStore, cfg.integrations, logger).also { it.register() }
        // Typed Any: a PlanExtension-typed result would be cast (and the class loaded) even
        // when Plan is absent, failing with NoClassDefFoundError for DataExtension.
        val planExtension: Any? = if (cfg.integrations.plan) hook<Any?>(this, "Plan", logger) {
            PlanExtension.register(PlanData(
                issuesPublished = { publicationTask.getIssueNumber().toLong() },
                printedReaders = { packService.loadedCount().toLong() },
                pendingSubmissions = { contributions.pending().size.toLong() },
                storiesFeaturing = { name -> archiveStore.getAll().sumOf { issue -> issue.sections.sumOf { s -> s.stories.count { name in it.players } } }.toLong() },
                contributionsPrinted = { uuid -> contributions.printedCount(uuid.toString()) },
            ), logger)
        } else null

        val contributionScreens = ContributionScreens(contributions, cfg.contributionLimits, cfg.newspaper.title)
        val contributionCommands = if (cfg.contributionsEnabled) ContributionCommands(
            contributions, contributionScreens, clients,
            clients.floodgate?.let { BedrockContributions(it, contributions, contributionScreens) },
        ) else null

        // Every printShop.onPrinted(...) consumer (pack, newsstands, map markers,
        // Standard.site/Discord) is registered above; starting now means the
        // synchronous restore-and-print on enable/reload reaches all of them.
        publicationTask.start()

        server.pluginManager.registerEvents(object : org.bukkit.event.Listener {
            @org.bukkit.event.EventHandler
            fun onJoin(event: org.bukkit.event.player.PlayerJoinEvent) {
                publicationTask.deliverToPlayer(event.player)
            }
        }, this)

        val headlineTicker = HeadlineTicker(
            plugin = this,
            logger = logger,
            intervalTicks = cfg.tickerInterval,
            getLatestNewspaper = { publicationTask.getLatestNewspaper() },
        ).also { it.start() }

        val papiExpansion = if (cfg.papiEnabled) {
            try {
                val exp = ChroniclerExpansion(this, sessionStore)
                exp.register()
                logger.info("PlaceholderAPI expansion registered.")
                exp
            } catch (_: NoClassDefFoundError) {
                logger.info("PlaceholderAPI not found, expansion skipped.")
                null
            }
        } else null

        val command = ChroniclerCommand(this, messages, subscribeStore)
        val registered = try {
            getCommand("chronicler")?.let { cmd ->
                cmd.setExecutor(command)
                cmd.setTabCompleter(command)
                true
            } ?: false
        } catch (_: UnsupportedOperationException) {
            false
        }
        if (!registered) {
            val cmd = object : Command("chronicler") {
                override fun execute(sender: org.bukkit.command.CommandSender, label: String, args: Array<out String>): Boolean {
                    return command.onCommand(sender, this, label, args)
                }
                override fun tabComplete(sender: org.bukkit.command.CommandSender, alias: String, args: Array<out String>): MutableList<String> {
                    return (command.onTabComplete(sender, this, alias, args) ?: emptyList()).toMutableList()
                }
            }
            cmd.description = "Chronicler commands."
            cmd.setAliases(listOf("clr"))
            cmd.permission = "chronicler.use"
            val commandMap = server::class.java.getMethod("getCommandMap").invoke(server) as org.bukkit.command.CommandMap
            commandMap.register("chronicler", cmd)
        }

        return PluginState(
            config = cfg,
            messages = messages,
            eventStore = eventStore,
            sessionStore = sessionStore,
            subscribeStore = subscribeStore,
            archiveStore = archiveStore,
            llmProvider = llmProvider,
            llmHealth = llmHealth,
            generator = generator,
            bookRenderer = bookRenderer,
            webRenderer = webRenderer,
            publicationTask = publicationTask,
            headlineTicker = headlineTicker,
            papiExpansion = papiExpansion,
            economyTracker = economyTracker,
            sessionTracker = sessionTracker,
            reader = reader,
            packService = packService,
            printShop = printShop,
            newsstands = newsstands,
            standardSite = standardSite,
            discord = discord,
            newsHooks = newsHooks,
            planExtension = planExtension,
            contributionCommands = contributionCommands,
            command = command,
        )
    }

    fun removeIssueFromPlayer(player: Player) {
        val key = NamespacedKey(this, "chronicler_issue")
        val toRemove = player.inventory.contents.filterNotNull().filter { it.itemMeta?.persistentDataContainer?.has(key, PersistentDataType.INTEGER) == true }
        toRemove.forEach { player.inventory.remove(it) }
    }

    /** Opens/hands the latest issue to [player]. Returns false (with a message to [player]) if none exists or their inventory is full. */
    fun giveNewspaper(player: Player): Boolean {
        val s = state ?: return false
        val book = s.publicationTask.getLatestBook()
        if (book == null) {
            player.sendMessage(s.messages.noIssue())
            return false
        }
        // Tag the book so we can detect when it's opened
        val meta = book.itemMeta
        if (meta != null) {
            val key = NamespacedKey(this, "chronicler_issue")
            meta.persistentDataContainer.set(key, PersistentDataType.INTEGER, 1)
            book.itemMeta = meta
        }
        if (s.config.reader.newspaperMode) s.reader.open(player)
        if (player.inventory.firstEmpty() == -1) {
            player.sendMessage(s.messages.inventoryFull())
            return false
        }
        player.inventory.addItem(book)
        player.sendMessage(s.messages.delivering())
        return true
    }

    fun publishNow(): Boolean = state?.publicationTask?.publishNow() ?: false

    fun createDraft(onComplete: (Newspaper?) -> Unit): Boolean =
        state?.publicationTask?.createDraftAsync(onComplete) ?: false
    fun getDraft(): Newspaper? = state?.publicationTask?.getDraft()
    fun publishDraft(): Boolean = state?.publicationTask?.publishDraft() ?: false
    fun removeDraftStory(section: Int, story: Int): Boolean = state?.publicationTask?.removeDraftStory(section, story) ?: false
    fun editDraftStory(section: Int, story: Int, headline: String?, body: String?): Boolean =
        state?.publicationTask?.editDraftStory(section, story, headline, body) ?: false

    fun recordTestEvent(type: EventType, sender: org.bukkit.command.CommandSender): ChronicleEvent? {
        val store = state?.eventStore ?: return null
        val player = sender as? Player
        val playerName = player?.name ?: sender.name
        val details = buildTestDetails(type, playerName)
        val event = ChronicleEvent(
            type = type,
            timestamp = System.currentTimeMillis(),
            playerName = playerName,
            playerUuid = player?.uniqueId?.toString() ?: "",
            world = player?.world?.name ?: "world",
            details = details,
        )
        store.record(event)
        return event
    }

    private fun buildTestDetails(type: EventType, player: String): Map<String, String> {
        return when (type) {
            EventType.DEATH -> mapOf("message" to "$player was slain by Zombie")
            EventType.KILL -> mapOf("entity" to "ZOMBIE", "entityName" to "Zombie")
            EventType.PVP_KILL -> mapOf("message" to "$player was slain by ${player}2", "killer" to "${player}2", "killerUuid" to "uuid-${player}2")
            EventType.ADVANCEMENT -> mapOf("advancement" to "story/root", "displayName" to "Taking Inventory")
            EventType.BIOME_DISCOVERY -> mapOf("biome" to "plains")
            EventType.BLOCK_PLACE -> mapOf("block" to "STONE", "x" to "0", "z" to "0")
            EventType.BLOCK_BREAK -> mapOf("block" to "DIRT", "x" to "0", "z" to "0")
            EventType.ORE_DISCOVERY -> mapOf("ore" to "DIAMOND_ORE", "block" to "Diamond Ore")
            EventType.TRADE -> mapOf("amount" to "3")
            EventType.END_ENTER -> mapOf("fromWorld" to "world", "firstTime" to "true", "count" to "1")
            EventType.CHAT -> mapOf("message" to "Hello everyone!")
            EventType.CRAFT -> mapOf("item" to "DIAMOND_SWORD")
            EventType.ENCHANT -> mapOf("item" to "DIAMOND_CHESTPLATE", "level" to "30")
            EventType.FISH -> mapOf("caught" to "COD")
            EventType.SLEEP -> mapOf("bed" to "true")
            EventType.ITEM_CONSUME -> mapOf("item" to "GOLDEN_APPLE")
            EventType.ITEM_BREAK -> mapOf("item" to "DIAMOND_PICKAXE")
            EventType.SHEAR -> mapOf("entity" to "SHEEP")
            EventType.FURNACE_EXTRACT -> mapOf("item" to "IRON_INGOT", "amount" to "16")
            EventType.PORTAL -> mapOf("from" to "world", "to" to "world_nether", "cause" to "portal")
            EventType.TELEPORT -> mapOf("cause" to "command", "from" to "world", "to" to "world_nether")
            EventType.EXPLOSION -> mapOf("source" to "CREEPER", "blocks" to "5")
            EventType.LIGHTNING -> mapOf("x" to "100", "z" to "200")
            EventType.WEATHER -> mapOf("raining" to "true")
            EventType.THUNDER -> mapOf("thundering" to "true")
            EventType.RAID -> mapOf("location" to "Village at 100, 200")
            EventType.STRUCTURE_GROW -> mapOf("species" to "oak", "blocks" to "20")
            EventType.TAME -> mapOf("entity" to "WOLF")
            EventType.BREED -> mapOf("entity" to "SHEEP")
            EventType.SHEEP_DYE -> mapOf("colour" to "RED")
            EventType.PROJECTILE_LAUNCH -> mapOf("projectile" to "ARROW")
            EventType.POTION_THROW -> mapOf("affected" to "1")
            EventType.FIREWORK -> mapOf("effect" to "burst")
            EventType.RESPAWN -> mapOf("bedSpawn" to "true")
            EventType.KICK -> mapOf("reason" to "Flying is not enabled on this server")
            EventType.GAMEMODE -> mapOf("from" to "SURVIVAL", "to" to "CREATIVE")
            EventType.SIGN_EDIT -> mapOf("text" to "Welcome to the server!")
            EventType.VEHICLE_RIDE -> mapOf("vehicle" to "MINECART")
            EventType.BUCKET -> mapOf("action" to "fill", "bucket" to "WATER")
            EventType.RIPTIDE -> mapOf("item" to "TRIDENT")
            EventType.FLIGHT_TOGGLE -> mapOf("flying" to "true")
            EventType.GLIDE_TOGGLE -> mapOf("gliding" to "true")
            EventType.EGG_THROW -> mapOf("hatched" to "true")
            EventType.HANGING_BREAK -> mapOf("entity" to "ITEM_FRAME", "cause" to "entity")
            EventType.HANGING_PLACE -> mapOf("entity" to "PAINTING")
            EventType.SESSION_START -> mapOf("sessionCount" to "1")
            EventType.DISTANCE_MILESTONE -> mapOf("dist" to "10000")
            EventType.MILESTONE_LOGIN_STREAK -> mapOf("streak" to "7")
            EventType.MILESTONE_PLAYTIME -> mapOf("totalMinutes" to "600")
            EventType.FIRST_JOIN -> mapOf("firstJoin" to "true")
            EventType.PLAYER_JOIN -> emptyMap()
            EventType.PLAYER_LEAVE -> emptyMap()
            EventType.SESSION_END -> emptyMap()
            EventType.MESSAGE_SENT -> mapOf("command" to "msg")
            EventType.TOWN_FOUNDED -> mapOf("town" to "Oakhaven")
            EventType.TOWN_FALLEN -> mapOf("town" to "Oakhaven", "reason" to "ruined")
            EventType.TOWN_JOINED -> mapOf("town" to "Oakhaven")
            EventType.NATION_FOUNDED -> mapOf("nation" to "The Northern Reach")
            EventType.NATION_FALLEN -> mapOf("nation" to "The Northern Reach")
            EventType.NATION_JOINED -> mapOf("town" to "Oakhaven", "nation" to "The Northern Reach")
            EventType.WAR_DECLARED -> mapOf("attacker" to "Oakhaven", "defender" to "Stonebridge")
            EventType.WAR_ENDED -> mapOf("winner" to "Oakhaven", "loser" to "Stonebridge")
            EventType.SKILL_MILESTONE -> mapOf("skill" to "Mining", "level" to "500")
            EventType.RANK_UP -> mapOf("rank" to "veteran", "track" to "default")
            EventType.VOTE -> mapOf("service" to "ExampleList")
            EventType.SHOP_SALE -> mapOf("item" to "iron_ingot", "amount" to "32", "total" to "64.0", "owner" to "${player}2", "direction" to "sold")
            EventType.ENTITY_TRANSFORM -> mapOf("from" to "ZOMBIE", "to" to "DROWNED", "reason" to "drown")
            EventType.SLIME_SPLIT -> mapOf("count" to "2")
            EventType.CREEPER_POWER -> mapOf("cause" to "lightning")
            EventType.PIG_ZAP -> mapOf("pig" to "true", "zombie" to "true")
            EventType.FIRST_DEATH -> mapOf("message" to "$player discovered gravity")
            EventType.MILESTONE -> mapOf("milestone" to "100 days")
        }
    }

    fun previewNextIssue(onComplete: (Newspaper?) -> Unit): Boolean {
        val s = state ?: return false
        Bukkit.getAsyncScheduler().runNow(this) {
            val issue = runCatching {
                s.generator.generate(s.publicationTask.getIssueNumber() + 1, s.publicationTask.getLastPublishTime(), System.currentTimeMillis())
            }.getOrNull()
            Bukkit.getGlobalRegionScheduler().run(this) { onComplete(issue) }
        }
        return true
    }

    fun reloadPlugin() {
        teardown()
        reloadConfig()
        state = buildState()
    }

    fun getPackService(): ResourcePackService? = state?.packService

    fun getContributionCommands(): ContributionCommands? = state?.contributionCommands

    fun getNewsstands(): Newsstands? = state?.newsstands

    /** Re-sends the current issue to Standard.site and/or Discord (off the server thread). */
    fun announceAgain(targets: Set<String>): Boolean {
        val s = state ?: return false
        val printed = s.printShop.latest ?: return false
        Bukkit.getAsyncScheduler().runNow(this) { _ ->
            if ("standard-site" in targets) s.standardSite.publish(printed)
            if ("discord" in targets) s.discord.publish(printed)
        }
        return true
    }

    fun getWebPort(): Int = state?.config?.web?.port ?: 0

    fun getLastPublishTime(): Long = state?.publicationTask?.getLastPublishTime() ?: 0L

    fun getLatestNewspaper(): Newspaper? = state?.publicationTask?.getLatestNewspaper()

    fun getArchiveStore(): ArchiveStore? = state?.archiveStore

    fun getSessionStore(): SessionStore? = state?.sessionStore

    fun getEventStore(): EventStore? = state?.eventStore

    fun getNewspaperConfig() = state?.config?.newspaper

    fun getBookRenderer(): BookRenderer? = state?.bookRenderer

    fun getSubscribeStore(): SubscribeStore? = state?.subscribeStore

    fun getEconomyTracker(): EconomyTracker? = state?.economyTracker

    fun getStatus(): PluginStatus {
        val s = state
        return PluginStatus(
            enabled = s?.config?.enabled ?: false,
            schedule = buildString {
                append(s?.config?.schedule ?: "unknown")
                if (s?.config?.scheduleBase == uk.ewancroft.chronicler.config.ScheduleBase.IN_GAME) {
                    append(" (in-game)")
                }
            },
            issueNumber = s?.publicationTask?.getIssueNumber() ?: 0,
            eventCount = s?.eventStore?.allEvents()?.size ?: 0,
            llmAvailable = s?.llmHealth?.available ?: false,
            webEnabled = s?.config?.web?.enabled ?: false,
            webPort = s?.config?.web?.port ?: 0,
        )
    }

    private fun createProvider(cfg: uk.ewancroft.chronicler.config.LlmConfig): LlmProvider {
        return when (cfg.provider) {
            "openai", "openai-compatible" -> OpenAiProvider(cfg)
            "anthropic" -> AnthropicProvider(cfg)
            "lmstudio" -> LMStudioProvider(cfg)
            "cocore", "co/core" -> CoCoreProvider(cfg)
            else -> OllamaProvider(cfg)
        }
    }

    data class PluginStatus(
        val enabled: Boolean,
        val schedule: String,
        val issueNumber: Int,
        val eventCount: Int,
        val llmAvailable: Boolean,
        val webEnabled: Boolean,
        val webPort: Int,
    )
}
