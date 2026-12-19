package damien.nodeworks.config

import damien.nodeworks.script.ServerSafetySettings
import net.neoforged.neoforge.common.ModConfigSpec

/**
 * NeoForge [ModConfigSpec] for `serverconfig/nodeworks-server.toml`. Per-world
 * scope (each world gets its own copy seeded from the in-code defaults on first
 * load). Edit the file and run `/reload` (or restart the server) to push changes
 * through to in-flight script engines via [ServerPolicy].
 *
 * Sections:
 *   `[scripting]`                 wall-clock budgets and per-tick engine budgets
 *   `[scripting.rateLimits]`      per-op call caps (network + engine pools)
 *   `[scripting.sandbox]`         module allow-list and method deny-list
 */
object NodeworksServerConfig {

    val SOFT_ABORT_TOP_LEVEL_MS: ModConfigSpec.IntValue
    val SOFT_ABORT_CALLBACK_MS: ModConfigSpec.IntValue
    val TURN_OFF_AUTO_RUN_ON_TIMEOUT: ModConfigSpec.BooleanValue
    val INSTRUCTIONS_PER_WALL_CLOCK_CHECK: ModConfigSpec.IntValue
    val LOCAL_TICK_BUDGET_MS: ModConfigSpec.IntValue
    val GLOBAL_TICK_BUDGET_MS: ModConfigSpec.IntValue
    val MAX_PRINTS_PER_TICK: ModConfigSpec.IntValue
    val MAX_PLACEMENTS_PER_TICK: ModConfigSpec.IntValue
    val MAX_ITEM_MOVE_CALLS_PER_TICK: ModConfigSpec.IntValue
    val MAX_REDSTONE_WRITES_PER_TICK: ModConfigSpec.IntValue
    val MAX_VARIABLE_WRITES_PER_TICK: ModConfigSpec.IntValue
    val MAX_ERROR_LOGS_PER_TICK: ModConfigSpec.IntValue
    val MAX_ITEMS_MOVED_PER_TICK_PER_NETWORK: ModConfigSpec.IntValue
    val MAX_ITEMS_PER_PRESET_RUN: ModConfigSpec.IntValue
    val MAX_ITEM_MOVE_MS_PER_TICK_PER_NETWORK: ModConfigSpec.IntValue
    val EXACT_STOCKER_COUNTS: ModConfigSpec.BooleanValue
    val STOCKER_COUNT_MAX_AGE_TICKS: ModConfigSpec.IntValue
    val EXACT_STOCKER_COUNTS_OTHER_STORAGES: ModConfigSpec.BooleanValue
    val MAX_CALLBACKS_PER_KIND: ModConfigSpec.IntValue
    val MULTI_HANDLER_MAX_SETS: ModConfigSpec.IntValue
    val ENABLED_MODULES: ModConfigSpec.ConfigValue<List<String>>
    val DISABLED_METHODS: ModConfigSpec.ConfigValue<List<String>>
    val OBSERVER_DENIED_BLOCKS: ModConfigSpec.ConfigValue<List<String>>
    val USER_DENIED_ITEMS: ModConfigSpec.ConfigValue<List<String>>
    val NETWORK_CONTROLLER_CHUNK_LOADING: ModConfigSpec.BooleanValue
    val GRAPPLE_MAX_DISTANCE: ModConfigSpec.IntValue
    val GRAPPLE_ENTITIES: ModConfigSpec.BooleanValue

    val SPEC: ModConfigSpec

    init {
        val builder = ModConfigSpec.Builder()

        builder
            .comment(
                " Script execution safety.",
                " Wall-clock soft-abort budgets for the Nodeworks scripting terminal,",
                " bounds runaway scripts so a `while true do end` cannot hang the server tick."
            )
            .push("scripting")

        SOFT_ABORT_TOP_LEVEL_MS = builder
            .comment(
                " Wall-clock budget for the top-level chunk (`main`) before the script is",
                " soft-aborted. Longer than the callback budget because legit setup work",
                " (building large route tables, seeding presets) can plausibly take several",
                " seconds. On timeout the terminal's `autoRun` flag is cleared and a",
                " `lastError` is persisted so the bad script doesn't re-fire on world load."
            )
            .defineInRange(
                "topLevelSoftAbortMs",
                ServerSafetySettings.Defaults.topLevelSoftAbortMs.toInt(),
                100,
                600_000,
            )

        SOFT_ABORT_CALLBACK_MS = builder
            .comment(
                " Wall-clock budget for each callback invocation (scheduler tick callbacks,",
                " redstone/observer onChange, processing handlers). Each invocation gets a",
                " fresh budget. A script that just registers handlers and exits consumes no",
                " budget while idle. On timeout the offending callback is evicted from its",
                " registry so it cannot re-fire next tick."
            )
            .defineInRange(
                "callbackSoftAbortMs",
                ServerSafetySettings.Defaults.callbackSoftAbortMs.toInt(),
                100,
                600_000,
            )

        TURN_OFF_AUTO_RUN_ON_TIMEOUT = builder
            .comment(
                " When the top-level chunk soft-aborts, automatically clear `autoRun` on the",
                " terminal so the next world load doesn't re-trigger the bad script. Closes",
                " the per-chunk-load grief vector (a `while true do end` saved with autoRun",
                " on pinning the server tick on every restart). Recommended: true."
            )
            .define(
                "turnOffAutoRunOnTimeout",
                ServerSafetySettings.Defaults.turnOffAutoRunOnTimeout,
            )

        INSTRUCTIONS_PER_WALL_CLOCK_CHECK = builder
            .comment(
                " How many Lua bytecode instructions between wall-clock checks inside the",
                " guarded debug hook. Lower = tighter timeout bounding when the script is in",
                " a tight loop calling slow Kotlin functions (the hook is starved while Lua",
                " is inside Kotlin code, so the check frequency caps how many slow calls",
                " slip past the budget). 32 keeps overhead negligible while bounding the",
                " per-iteration overrun tightly. Heavy compute scripts pay slightly more",
                " but absolute cost is microseconds per tick."
            )
            .defineInRange(
                "instructionsPerWallClockCheck",
                ServerSafetySettings.Defaults.instructionsPerWallClockCheck,
                1,
                65_536,
            )

        LOCAL_TICK_BUDGET_MS = builder
            .comment(
                " Per-engine wall-clock budget within a single server tick. When an engine",
                " exhausts this, remaining callbacks (scheduler tasks, redstone/observer",
                " pollers) defer to the next tick so the server stays responsive even if",
                " an engine has heavy work to do. A single callback that runs longer than",
                " this still completes (bounded by callbackSoftAbortMs cumulatively); the",
                " budget only applies between callbacks, not within them."
            )
            .defineInRange(
                "localTickBudgetMs",
                ServerSafetySettings.Defaults.localTickBudgetMs.toInt(),
                1,
                10_000,
            )

        GLOBAL_TICK_BUDGET_MS = builder
            .comment(
                " Total wall-clock budget for all Lua execution across every running engine",
                " per server tick. When this is exhausted, remaining engines are skipped",
                " entirely for this tick. Combined with localTickBudgetMs, this bounds the",
                " worst-case Lua time one server tick can spend on scripts regardless of",
                " how many engines are active."
            )
            .defineInRange(
                "globalTickBudgetMs",
                ServerSafetySettings.Defaults.globalTickBudgetMs.toInt(),
                1,
                10_000,
            )

        builder.pop()
        builder
            .comment(
                " Per-tick op rate limits.",
                " Each call to a script-callable op that generates packets or container",
                " sync events is counted per tick; calls past the cap return early without",
                " sending packets, defending against the kind of accidental DDoS that the",
                " wall-clock hook alone can't catch (a tight loop fires faster than clients",
                " drain, hanging the server tick on Netty buffer pressure).",
                " Set any of these to 0 for 'unlimited' on trusted / singleplayer servers.",
                "",
                " Split into two pools:",
                "   network: shared across all terminals on the same network. Multiple",
                "            terminals running the same offending script can't multiply",
                "            the cap by spreading themselves across terminals.",
                "   engine:  per-terminal, for state that's genuinely script-internal",
                "            (callback registry size). Each engine has its own pool",
                "            because these aren't shared network resources."
            )
            .push("scripting.rateLimits")
            .push("network")

        MAX_PLACEMENTS_PER_TICK = builder
            .comment(
                " Max script-driven block placements per tick per network (placer:place).",
                " Each placement fires a BlockUpdatePacket and neighbour updates; placement",
                " is heavy, so this cap is the lowest by default."
            )
            .defineInRange(
                "maxPlacementsPerTick",
                ServerSafetySettings.Defaults.maxPlacementsPerTick,
                0,
                100_000,
            )

        MAX_ITEM_MOVE_CALLS_PER_TICK = builder
            .comment(
                " Max network/card insert/tryInsert/route calls per tick per network. Per-call",
                " cap, separate from maxItemsMovedPerTickPerNetwork which limits item count",
                " rather than call count. A single call can move a stack of 64; the call cap",
                " bounds packet flood from menu syncs, the item cap bounds bulk throughput."
            )
            .defineInRange(
                "maxItemMoveCallsPerTick",
                ServerSafetySettings.Defaults.maxItemMoveCallsPerTick,
                0,
                100_000,
            )

        MAX_REDSTONE_WRITES_PER_TICK = builder
            .comment(
                " Max script-driven redstone signal writes per tick per network (redstone:set).",
                " Each write triggers neighbour-change updates."
            )
            .defineInRange(
                "maxRedstoneWritesPerTick",
                ServerSafetySettings.Defaults.maxRedstoneWritesPerTick,
                0,
                100_000,
            )

        MAX_VARIABLE_WRITES_PER_TICK = builder
            .comment(
                " Max script-driven variable card writes per tick per network (var:set, var:cas).",
                " Each write fires setChanged + sendBlockUpdated."
            )
            .defineInRange(
                "maxVariableWritesPerTick",
                ServerSafetySettings.Defaults.maxVariableWritesPerTick,
                0,
                100_000,
            )

        MAX_PRINTS_PER_TICK = builder
            .comment(
                " Max script `print(...)` calls per tick per network. Each print sends a chat",
                " packet to nearby players, so the actual shared resource is the player's",
                " network bandwidth, not any per-terminal channel. Per-network so a player",
                " can't multiply the cap by spreading bad scripts across N terminals."
            )
            .defineInRange(
                "maxPrintsPerTick",
                ServerSafetySettings.Defaults.maxPrintsPerTick,
                0,
                100_000,
            )

        MAX_ERROR_LOGS_PER_TICK = builder
            .comment(
                " Max error-log dispatches per tick per network. Same packet path as",
                " maxPrintsPerTick but for error-log calls (bug spam from a loop).",
                " Counted separately so legit error reporting isn't starved by a noisy script."
            )
            .defineInRange(
                "maxErrorLogsPerTick",
                ServerSafetySettings.Defaults.maxErrorLogsPerTick,
                0,
                100_000,
            )

        MAX_ITEMS_MOVED_PER_TICK_PER_NETWORK = builder
            .comment(
                " Max items moved per tick per network across all script insert and",
                " tryInsert calls. Independent of maxItemMoveCallsPerTick (a single call",
                " can move many items, so call count != item count). When exhausted,",
                " tryInsert silently moves what it can and insert fails with an error in the",
                " terminal. The default of 16384 is 256 full stacks per tick. 0 also means",
                " 16384, this one has no unlimited setting."
            )
            .defineInRange(
                "maxItemsMovedPerTickPerNetwork",
                ServerSafetySettings.Defaults.maxItemsMovedPerTickPerNetwork.toInt(),
                0,
                Int.MAX_VALUE,
            )

        MAX_ITEMS_PER_PRESET_RUN = builder
            .comment(
                " Max items one importer or stocker run moves. Separate from",
                " maxItemsMovedPerTickPerNetwork, each preset gets its own allowance per run.",
                " A run that hits it stops and the rest moves on later runs. 0, or anything",
                " above 16384, means 16384, this one has no unlimited setting."
            )
            .defineInRange(
                "maxItemsPerPresetRun",
                ServerSafetySettings.Defaults.maxItemsPerPresetRun.toInt(),
                0,
                Int.MAX_VALUE,
            )

        MAX_ITEM_MOVE_MS_PER_TICK_PER_NETWORK = builder
            .comment(
                " Milliseconds per tick per network that tryInsert moves may spend, and the time",
                " each importer or stocker run gets. A move that runs out stops and keeps what",
                " already moved, the rest moves on later ticks. This is the backstop for storages",
                " slow enough that even maxItemsMovedPerTickPerNetwork items take too long, so it",
                " can't be turned off."
            )
            .defineInRange(
                "maxItemMoveMsPerTickPerNetwork",
                ServerSafetySettings.Defaults.maxItemMoveMsPerTickPerNetwork.toInt(),
                1,
                50,
            )

        EXACT_STOCKER_COUNTS = builder
            .comment(
                " Only affects Applied Energistics 2 (ME) storage. Whether stockers count the",
                " items they keep in an ME network live on every run. Set to false on big servers",
                " to let stockers keeping exact items (every ensure and craft) in an ME network",
                " share a copy of its inventory up to stockerCountMaxAgeTicks old, so AE2 rebuilds",
                " its inventory view once per that many ticks instead of on every tick a stocker",
                " runs. Nodeworks' own moves and crafts update the copy at once, only outside",
                " changes (players, other mods) show up late, and a stocker counts live again",
                " before it moves or crafts anything. All other storages (chests, drawers,",
                " Sophisticated Storage and so on) are covered by exactStockerCountsOtherStorages."
            )
            .define(
                "exactStockerCounts",
                ServerSafetySettings.Defaults.exactStockerCounts,
            )

        STOCKER_COUNT_MAX_AGE_TICKS = builder
            .comment(
                " How old, in ticks, a shared inventory copy may get when exactStockerCounts",
                " (AE2) or exactStockerCountsOtherStorages (everything else) is false. 20 ticks",
                " is one second."
            )
            .defineInRange(
                "stockerCountMaxAgeTicks",
                ServerSafetySettings.Defaults.stockerCountMaxAgeTicks,
                1,
                1200,
            )

        EXACT_STOCKER_COUNTS_OTHER_STORAGES = builder
            .comment(
                " Like exactStockerCounts, for every storage that is NOT Applied Energistics 2:",
                " chests, drawers, Sophisticated Storage, storage controllers and so on. Set to",
                " false to let stockers keeping exact items (every ensure and craft) share a copy",
                " of each such storage's contents up to stockerCountMaxAgeTicks old, instead of",
                " each one reading every slot on every run. Unlike the AE2 copy, Nodeworks' own",
                " moves show up only when the copy is next made. A stocker counts live again",
                " before it moves or crafts anything, so this only delays when it notices a change."
            )
            .define(
                "exactStockerCountsOtherStorages",
                ServerSafetySettings.Defaults.exactStockerCountsOtherStorages,
            )

        builder.pop()
        builder.push("engine")

        MAX_CALLBACKS_PER_KIND = builder
            .comment(
                " Max simultaneously-registered callbacks per kind per engine (scheduler",
                " tasks, redstone handlers, observer handlers, processing handlers, presets).",
                " The 257th registration throws a fatal Lua error and locks the terminal,",
                " so a recursive self-register pattern (a callback that registers another",
                " callback each time it fires) crashes loud rather than slowly bloating the",
                " registry. Per-engine because the registry is script-internal state."
            )
            .defineInRange(
                "maxCallbacksPerKind",
                ServerSafetySettings.Defaults.maxCallbacksPerKind,
                0,
                100_000,
            )

        MULTI_HANDLER_MAX_SETS = builder
            .comment(
                " Processing Sets one Multi-Processing Handler may own. Raising it lets one",
                " block drive more recipes through the same machines."
            )
            .defineInRange(
                "multiHandlerMaxSets",
                ServerSafetySettings.Defaults.multiHandlerMaxSets,
                1,
                64,
            )

        builder.pop()
        builder.pop()
        builder
            .comment(
                " Sandbox controls.",
                " Allow-list for optional Lua standard libraries, deny-list for individual",
                " script API methods. Server-side enforcement: a disabled method throws a",
                " 'disabled on this server' Lua error when called. Trusted / singleplayer",
                " servers can leave both at defaults (full set enabled, deny-list empty)."
            )
            .push("scripting.sandbox")

        ENABLED_MODULES = builder
            .comment(
                " Optional Lua standard libraries to load on engine startup.",
                " Available: bit32 (bitwise ops), table, string, math.",
                " The base library (print, pairs, tostring, etc.) and the package library",
                " (required by `require`) load unconditionally. The `package` global itself",
                " is always nil'd so scripts can't reach package.loadlib / searchers.",
                " Comment out (delete) entries to strip individual libs."
            )
            .defineList(
                "enabledModules",
                ServerSafetySettings.Defaults.enabledModules.toList(),
                { "math" },
            ) { obj -> obj is String && obj in ALLOWED_MODULE_NAMES }

        DISABLED_METHODS = builder
            .comment(
                " Deny-list of script API methods. Format: \"Type:method\" exact match.",
                " Calling any of these from a script throws a Lua error.",
                "",
                " Type names:",
                "   Network            global network table (network:insert, network:tryInsert, etc.)",
                "   Scheduler          global scheduler table (scheduler:tick, second, delay, cancel)",
                "   CardHandle         storage card methods (insert, tryInsert, find, findEach, count, face, slots)",
                "   RedstoneCard       redstone card methods (powered, strength, set, onChange)",
                "   ObserverCard       observer card methods (block, state, data, energy, onChange)",
                "   VariableHandle     variable card methods (get, set, cas, increment, decrement, etc.)",
                "   PlacerHandle       placer methods (place, block, isBlocked)",
                "   BreakerHandle      breaker methods (mine, cancel, block, state, isMining, progress)",
                "",
                " Recommended public-server posture:",
                "   disabledMethods = [\"CardHandle:insert\", \"Network:insert\"]",
                " (forces scripts to use the partial-success tryInsert variants, which",
                "  interact better with the per-tick item budget)."
            )
            .defineListAllowEmpty(
                "disabledMethods",
                ServerSafetySettings.Defaults.disabledMethods.toList(),
                { "Network:insert" },
            ) { it is String }

        OBSERVER_DENIED_BLOCKS = builder
            .comment(
                " Blocks whose data `ObserverCard:data()` won't read, for blocks you",
                " don't want scripts to see the internals of. Bare ids match exactly,",
                " entries starting with `#` match a block tag. Reading a listed block",
                " throws an error in the script. To turn off `data()` everywhere,",
                " add \"ObserverCard:data\" to disabledMethods instead.",
                " Example: [\"nodeworks:terminal\", \"#c:chests\"]",
                " Empty list = no restrictions."
            )
            .defineListAllowEmpty(
                "observerDeniedBlocks",
                ServerSafetySettings.Defaults.observerDeniedBlocks,
                { "minecraft:chest" },
            ) { it is String }

        builder.pop()
        builder
            .comment(
                " Device policy controls.",
                " Per-device safety limits that aren't script-execution related."
            )
            .push("devices")

        USER_DENIED_ITEMS = builder
            .comment(
                " Items the User device refuses to drive. Bare ids match exactly,",
                " entries starting with `#` match an item tag (resolved against the",
                " active level's registry, so modded tags work without extra setup).",
                " Defaults block food and ranged-weapon abuse (auto-feed, auto-bow",
                " farms). Add `#c:tools/melee_weapon` to also block sword automation.",
                " Empty list = no restrictions."
            )
            .defineListAllowEmpty(
                "userDeniedItems",
                ServerSafetySettings.Defaults.userDeniedItems,
                { "#c:foods" },
            ) { it is String }

        NETWORK_CONTROLLER_CHUNK_LOADING = builder
            .comment(
                " Whether the Network Controller can force-load chunks. Disable to",
                " let another chunk-loading mod handle it. When false, the chunk-",
                " load toggle is hidden from the Controller's GUI and any existing",
                " claims drop on the next controller tick."
            )
            .define(
                "networkControllerChunkLoading",
                ServerSafetySettings.Defaults.networkControllerChunkLoading,
            )

        GRAPPLE_MAX_DISTANCE = builder
            .comment(
                " Max range in blocks for the Grapple Beam's attach raycast."
            )
            .defineInRange(
                "grappleMaxDistance",
                ServerSafetySettings.Defaults.grappleMaxDistance,
                4,
                256,
            )

        GRAPPLE_ENTITIES = builder
            .comment(
                " Whether the Grapple Beam can attach to and pull entities.",
                " Set to false to restrict grapples to terrain only."
            )
            .define(
                "grappleEntities",
                ServerSafetySettings.Defaults.grappleEntities,
            )

        builder.pop()
        SPEC = builder.build()
    }

    /** Names valid for the [ENABLED_MODULES] config value. Anything outside this
     *  set gets silently dropped on load (NeoForge calls our validator and
     *  treats invalid entries as missing, falling back to the default list). */
    private val ALLOWED_MODULE_NAMES: Set<String> = setOf("bit32", "table", "string", "math")

    /** Snapshot the current spec values into a [ServerSafetySettings] instance.
     *  Called by the config-event listener on load and reload. */
    fun snapshot(): ServerSafetySettings = ServerSafetySettings(
        topLevelSoftAbortMs = SOFT_ABORT_TOP_LEVEL_MS.get().toLong(),
        callbackSoftAbortMs = SOFT_ABORT_CALLBACK_MS.get().toLong(),
        turnOffAutoRunOnTimeout = TURN_OFF_AUTO_RUN_ON_TIMEOUT.get(),
        instructionsPerWallClockCheck = INSTRUCTIONS_PER_WALL_CLOCK_CHECK.get(),
        localTickBudgetMs = LOCAL_TICK_BUDGET_MS.get().toLong(),
        globalTickBudgetMs = GLOBAL_TICK_BUDGET_MS.get().toLong(),
        maxPrintsPerTick = MAX_PRINTS_PER_TICK.get(),
        maxPlacementsPerTick = MAX_PLACEMENTS_PER_TICK.get(),
        maxItemMoveCallsPerTick = MAX_ITEM_MOVE_CALLS_PER_TICK.get(),
        maxRedstoneWritesPerTick = MAX_REDSTONE_WRITES_PER_TICK.get(),
        maxVariableWritesPerTick = MAX_VARIABLE_WRITES_PER_TICK.get(),
        maxErrorLogsPerTick = MAX_ERROR_LOGS_PER_TICK.get(),
        maxItemsMovedPerTickPerNetwork = MAX_ITEMS_MOVED_PER_TICK_PER_NETWORK.get().toLong(),
        maxItemsPerPresetRun = MAX_ITEMS_PER_PRESET_RUN.get().toLong(),
        maxItemMoveMsPerTickPerNetwork = MAX_ITEM_MOVE_MS_PER_TICK_PER_NETWORK.get().toLong(),
        exactStockerCounts = EXACT_STOCKER_COUNTS.get(),
        stockerCountMaxAgeTicks = STOCKER_COUNT_MAX_AGE_TICKS.get(),
        exactStockerCountsOtherStorages = EXACT_STOCKER_COUNTS_OTHER_STORAGES.get(),
        maxCallbacksPerKind = MAX_CALLBACKS_PER_KIND.get(),
        multiHandlerMaxSets = MULTI_HANDLER_MAX_SETS.get(),
        enabledModules = ENABLED_MODULES.get().toSet(),
        disabledMethods = DISABLED_METHODS.get().toSet(),
        observerDeniedBlocks = OBSERVER_DENIED_BLOCKS.get().toList(),
        userDeniedItems = USER_DENIED_ITEMS.get().toList(),
        networkControllerChunkLoading = NETWORK_CONTROLLER_CHUNK_LOADING.get(),
        grappleMaxDistance = GRAPPLE_MAX_DISTANCE.get(),
        grappleEntities = GRAPPLE_ENTITIES.get(),
    )
}
