package damien.nodeworks.script

/**
 * Tunables for the script-execution safety layer. Read from
 * `serverconfig/nodeworks-server.toml` at server start and live-reloaded on
 * `/reload`. [ServerPolicy] holds the active instance, [LuaExecGate] reads
 * from it on every gated entry so config edits propagate without engine
 * restarts.
 *
 * Times are in **milliseconds** (rather than NeoForge `Duration` strings)
 * because `ModConfigSpec` doesn't natively parse duration strings and an
 * integer ms config value is the lowest-friction path for both code and
 * admins.
 */
data class ServerSafetySettings(
    /** Wall-clock budget for the top-level chunk (`main`). Slightly longer than
     *  the callback budget because legit setup work (building large route
     *  tables, seeding presets, registering many handlers) can plausibly take
     *  a couple seconds. A runaway top-level script can pin the server tick
     *  for the full duration of this budget, the per-tick budget defers
     *  *between* callbacks, not within them, so keep it short. */
    val topLevelSoftAbortMs: Long = 3_000,

    /** Wall-clock budget for each callback invocation: scheduler tick callbacks,
     *  redstone/observer onChange, processing handlers, route predicates, breaker
     *  drop handlers. Each invocation gets a fresh budget. A script idle on
     *  registered handlers consumes no budget. */
    val callbackSoftAbortMs: Long = 1_000,

    /** When the top-level chunk soft-aborts, automatically clear `autoRun` on the
     *  terminal so the next world load doesn't re-trigger the bad script. The
     *  per-chunk-load grief vector (a `while true do end` saved with autoRun on
     *  pinning the server tick on every restart) closes when this is true. */
    val turnOffAutoRunOnTimeout: Boolean = true,

    /** How many bytecode instructions between wall-clock checks inside the
     *  guarded debug hook. Lower = tighter timeout enforcement when the script is
     *  in a tight Lua loop calling slow Kotlin functions (e.g. `while true do
     *  print() end`, the hook is starved while Lua is inside the Kotlin call,
     *  so the check frequency bounds how many slow calls slip past the budget).
     *  32 keeps overhead negligible (~50ns × 32 bytecodes worth of script work)
     *  while bounding the per-loop-iteration overrun tightly. Heavy compute-bound
     *  scripts pay slightly more but the absolute cost is microseconds per tick. */
    val instructionsPerWallClockCheck: Int = 32,

    /** Per-engine wall-clock budget within a single server tick. When an engine
     *  exhausts this, remaining callbacks (scheduler tasks, redstone/observer
     *  pollers) defer to the next tick. Doesn't yield mid-callback. A single
     *  callback that runs longer than this still completes (bounded by
     *  [callbackSoftAbortMs] cumulatively), but the engine's other work is
     *  pushed off so the server tick stays responsive. */
    val localTickBudgetMs: Long = 5,

    /** Total wall-clock budget for ALL Lua execution across every running engine
     *  per server tick. When this is exhausted, remaining engines are skipped
     *  entirely for this tick. Combined with [localTickBudgetMs], this bounds
     *  the worst-case Lua time one tick can consume regardless of how many
     *  engines are active. */
    val globalTickBudgetMs: Long = 10,

    // -- Per-tick op rate limits ---------------------------------------------
    //
    // Each call to a script-callable op that generates outbound packets or
    // `setChanged` cascades is counted against its limiter. When the cap is
    // hit, further calls in the same tick return early without doing the work
    // (and without sending packets). Bounds the worst-case packet flood from
    // a tight loop calling these ops, defending against the kind of accidental
    // server DDoS that the wall-clock hook alone can't catch (Netty's outbound
    // buffer can saturate before the hook fires, hanging the tick).
    //
    // 0 on any of these means "unlimited", singleplayer or trusted servers
    // can opt out of all rate limiting by setting them to 0 in the config.

    /** Max script-driven `print(...)` calls per tick per network. Each print
     *  dispatches a chat packet to every player in range, so the actual shared
     *  resource is the player's outbound bandwidth. Per-network bounds the
     *  flood across multi-terminal setups. */
    val maxPrintsPerTick: Int = 20,

    /** Max script-driven block placements per tick per network (placer:place).
     *  Each placement fires a BlockUpdatePacket to nearby clients + neighbour
     *  updates. Placement is naturally heavy, lower than the others. */
    val maxPlacementsPerTick: Int = 5,

    /** Max script-driven network/card insert/tryInsert/route calls per tick
     *  per network. Each call can fire `setChanged` on storage containers,
     *  triggering menu sync packets to anyone with a GUI open. Per-call cap,
     *  separate from [maxItemsMovedPerTickPerNetwork] which counts items
     *  rather than calls. */
    val maxItemMoveCallsPerTick: Int = 100,

    /** Max script-driven redstone signal writes per tick per network
     *  (redstone:set). Each write triggers neighbour-change updates. */
    val maxRedstoneWritesPerTick: Int = 20,

    /** Max script-driven variable card writes per tick per network
     *  (var:set, var:cas). Each write fires `setChanged` + `sendBlockUpdated`. */
    val maxVariableWritesPerTick: Int = 100,

    /** Max error-log dispatches per tick per network. Same packet path as
     *  [maxPrintsPerTick] but for `isError = true` log calls. Typically
     *  low-volume but a `pcall(function() error("x") end)` loop could abuse
     *  it. Counted separately from prints so legit error reporting isn't
     *  starved by a noisy script. */
    val maxErrorLogsPerTick: Int = 20,

    /** Max items moved per tick per network across all `network:insert` and
     *  `network:tryInsert` calls (and any future bulk-move paths that route
     *  through the same helper). Independent of [maxItemMoveCallsPerTick]
     *  (a single call can move 64 items, so call count != item count).
     *  When this is exhausted, `tryInsert` returns partial counts and atomic
     *  `insert` short-circuits to false. 0 means the default of 16384, 256 full
     *  stacks per tick, enough to drain big storage in seconds while keeping
     *  any one tick cheap. */
    val maxItemsMovedPerTickPerNetwork: Long = 16384,

    /** Max items one importer or stocker run moves. Separate from the script limit
     *  above, each preset gets its own allowance per run. A run that hits it stops
     *  and the rest moves on later runs, like a `tryInsert` in a loop. 0, or anything
     *  above 16384, means 16384, so one run's work stays bounded. */
    val maxItemsPerPresetRun: Long = 8192,

    /** Wall-clock time per tick per network that `tryInsert` moves may use, and the
     *  time each importer or stocker run gets. A move that runs out stops and keeps what
     *  already moved, so moving everything out of a huge storage is spread over ticks
     *  however the storage is built. Can't be turned off, this is the backstop for storages
     *  slow enough that even [maxItemsMovedPerTickPerNetwork] items take too long. */
    val maxItemMoveMsPerTickPerNetwork: Long = 10,

    /** Only affects AE2 (ME) storage: every other storage is always counted live.
     *
     *  Whether stockers count their stock live on every run. When false, a stocker
     *  keeping exact items (every `:ensure` and `:craft`) in an ME network reads a
     *  copy of that network's inventory up to [stockerCountMaxAgeTicks] old, shared
     *  by every stocker on it, so the ME system rebuilds its inventory view once per
     *  that many ticks instead of on every tick a stocker runs. Nodeworks' own moves
     *  and crafts update the copy at once, only outside changes (players, other mods)
     *  show up late. Other storages are always counted live. */
    val exactStockerCounts: Boolean = true,

    /** How old, in ticks, a shared inventory copy may get when [exactStockerCounts]
     *  (AE2) or [exactStockerCountsOtherStorages] (everything else) is off. */
    val stockerCountMaxAgeTicks: Int = 20,

    /** Like [exactStockerCounts], for every storage that is not AE2: chests, drawers,
     *  storage controllers. When false, stockers keeping exact items share a copy of each
     *  such storage's contents up to [stockerCountMaxAgeTicks] old instead of each walking
     *  every slot on every run. Unlike the AE2 copy, Nodeworks' own moves show up only
     *  when the copy is next made. A stocker counts live again before it moves or crafts
     *  anything, so this only delays when it notices a change. */
    val exactStockerCountsOtherStorages: Boolean = true,

    /** Max simultaneously-registered callbacks per kind, per engine. Each kind
     *  (scheduler tasks, redstone handlers, observer handlers, processing
     *  handlers, presets) has its own counter. The 257th `scheduler:tick(...)`
     *  or `redstone:onChange(...)` etc. throws a fatal [LuaError] so the
     *  script crashes loud rather than slowly leaking memory.
     *
     *  Catches the recursive-self-registration pattern (a callback that adds
     *  *another* callback every time it fires) before the registry bloats.
     *  Without this cap, such a script registers thousands of handlers, each
     *  of which fires on its own schedule, eventually saturating the per-tick
     *  budget AND building up unbounded memory. */
    val maxCallbacksPerKind: Int = 256,

    /** Processing Sets one Multi-Processing Handler may own. Each bound set is one
     *  registry entry and one row in its GUI, so the cap is about keeping a single
     *  block's picker and its open packet reasonable, not about server load. */
    val multiHandlerMaxSets: Int = 16,

    /** Set of optional Lua standard libraries to load on engine startup. Default
     *  contains the full set of currently-shipped libs so vanilla / trusted
     *  servers behave like an unrestricted sandbox. Admins on hostile servers
     *  comment out lines to strip individual libs (e.g. drop `bit32` from a
     *  pack that doesn't need it).
     *
     *  Hardcoded essentials (`base`, `package`) load regardless. Without `base`
     *  scripts have no `print`/`pairs`/`tostring`; without `package` `require`
     *  breaks. The `package` global itself is always nil'd so scripts can't
     *  reach `package.loadlib` / `package.searchers` regardless of this list. */
    val enabledModules: Set<String> = setOf("bit32", "table", "string", "math"),

    /** Set of `Type:method` entries the admin has disabled. Calling any of these
     *  from a script throws a [LuaError] with a clear "disabled on this server"
     *  message. Default empty.
     *
     *  Format is exact-match on the canonical method registration. Examples:
     *    `"Network:insert"`, `"CardHandle:insert"`, `"PlacerHandle:place"`,
     *    `"VariableHandle:set"`, `"RedstoneCard:set"`, `"Scheduler:tick"`. */
    val disabledMethods: Set<String> = emptySet(),

    /** Block ids and `#namespace:tag` patterns whose block entity data
     *  `ObserverCard:data()` refuses to read. For blocks an admin doesn't want
     *  scripts to see the internals of, while keeping `data()` on for the rest.
     *  Resolved by [ObserverDenyList]. Empty by default, nothing is excluded. */
    val observerDeniedBlocks: List<String> = emptyList(),

    /** Item ids and `#namespace:tag` patterns the User device refuses to drive.
     *  Stops automation from spamming food consumption (auto-feed exploits) or
     *  ranged-weapon shots (auto-bow farms) by default. Resolved by
     *  [damien.nodeworks.device.UserDenyList] which caches tag lookups against
     *  the active level's registry. Format: `"minecraft:bow"` for exact items,
     *  `"#c:foods"` for tags. */
    val userDeniedItems: List<String> = listOf("#c:foods", "#c:tools/ranged_weapon"),

    /** Whether the Network Controller is allowed to force-load chunks. When
     *  false, the Controller's chunk-load toggle row is hidden and any
     *  existing claims are released on the next controller tick. */
    val networkControllerChunkLoading: Boolean = true,

    /** Max range in blocks for the Grapple Beam's attach raycast. */
    val grappleMaxDistance: Int = 24,

    /** Whether the Grapple Beam can attach to entities and pull them. False
     *  restricts grapples to terrain only. */
    val grappleEntities: Boolean = true,
) {
    companion object {
        /** Compiled-in defaults, used as the seed values when generating the
         *  config TOML for the first time and as the fallback when running in a
         *  context that hasn't loaded the config yet (unit tests, pre-init). */
        val Defaults: ServerSafetySettings = ServerSafetySettings()
    }
}
