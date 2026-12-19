---
navigation:
  parent: lua-api/index.md
  title: Stocker
  icon: minecraft:observer
categories:
  - api_types
  - api_preset
description: keep a target topped up by pulling, crafting, or both
---

# Stocker

The `stocker` global builds level maintainers. You set a target container, a
`:keep(n)` watermark, and a source (pull, craft, or both), and the stocker
tops the target up whenever it dips below the watermark. It never extracts
once the watermark is reached, if the player dumps extras in, they stay.

## Three source modes

A stocker chain starts with one of three factory methods, depending on where
you want items to come from.

### from

<LuaCode>
```lua
Stocker:from(...sources: string | CardHandle | network): StockerBuilder
```
</LuaCode>

Pull from specific cards or the network pool. Never crafts if short. Good for
"pull from this specific buffer chest" or "pull from the pool, wait if empty."
Pair with [`:filter`](./stocker.md#filter) to match only a specific item type, without a
filter the stocker tops up the target to `:keep(n)` worth of any items.

<LuaCode>
```lua
-- Pull arrows from two specific chests
stocker:from("chest1", "chest2"):filter("$item:arrow"):to("dispenser"):keep(64):start()

-- Pull from the network pool, wait if the pool runs dry
stocker:from(network):filter("$item:arrow"):to("dispenser"):keep(64):start()
```
</LuaCode>

For `:ensure` and `:craft`, select a variant from autocomplete when several
outputs share an item id. The editor inserts the components in brackets after
the id. The stocker counts, moves and crafts that variant. A bare id counts
all variants toward the target.

### ensure

<LuaCode>
```lua
Stocker:ensure(itemId: string): StockerBuilder
```
</LuaCode>

Pull from the network pool first, craft the rest if the pool is short. The
most common form, covers the "always have N of this" pattern. Takes an exact
item id because crafting needs a concrete output to plan against.

<LuaCode>
```lua
stocker:ensure("minecraft:arrow"):to("dispenser"):keep(64):start()
stocker:ensure("minecraft:iron_ingot"):to(network):keep(256):start()
```
</LuaCode>

### craft

<LuaCode>
```lua
Stocker:craft(itemId: string): StockerBuilder
```
</LuaCode>

Always craft to maintain the level. Never pulls from existing storage. Useful
when you want to guarantee fresh output or when an ingredient is scarce and
you'd rather top up by crafting than by pulling from a shared chest.

<LuaCode>
```lua
stocker:craft("minecraft:bread"):to("foodChest"):keep(16):start()
```
</LuaCode>

## Required methods

### to

<LuaCode>
```lua
StockerBuilder:to(target: string | CardHandle | network): StockerBuilder
```
</LuaCode>

Sets the destination. Accepts a card alias, CardHandle object, or `network`
for "keep the level in the pool itself." The stocker counts matching items in
the target, when you use `network`, it counts across every storage card.
A Storage Card target keeps its own rules, so only items they allow are moved into it.

### keep

<LuaCode>
```lua
StockerBuilder:keep(amount: number): StockerBuilder
```
</LuaCode>

Target stock level. The stocker tops up to this count and stops. If the
current count ever exceeds this (player dumped extras in, another script
inserted, etc.), the stocker does nothing. It only ever fills, never drains.

## Optional methods

### filter

What counts toward `:keep(n)`, and what `:from` pulls. Leave it out to count any item.
You can pass several rules, call it more than once, or hand it a table.
Call it with nothing to start over. **`:ensure` and `:craft` set this for
you**, so you only need it with `:from`.

<LuaCode>
```lua
stocker
  :from("buffer")
  :filter("$item:arrow")
  :to("dispenser")
  :keep(64)
  :start()
```
</LuaCode>

### except

What to leave out of the count and the pull, even if `:filter` would take it.

<LuaCode>
```lua
-- A stack of arrows, but never the tipped ones
stocker:from("buffer")
  :filter("#minecraft:arrows")
  :except("minecraft:tipped_arrow")
  :to("dispenser")
  :keep(64)
  :start()
```
</LuaCode>

### batch

<LuaCode>
```lua
StockerBuilder:batch(size: number): StockerBuilder
```
</LuaCode>

Coalesces craft requests into this batch size. Default 0 means "craft exactly
what's missing" (so a shortfall of 3 crafts 3, even if the recipe is cheap).
Setting `:batch(64)` makes the stocker craft 64 at a time, which is useful
for recipes with large setup cost (multi-input, multi-step) where many tiny
crafts would thrash the CPU.

<LuaCode>
```lua
stocker:craft("minecraft:iron_ingot"):to("chest"):keep(64):batch(32):start()
-- Shortfall of 10 crafts a full 32, target may temporarily hold 74 after delivery.
```
</LuaCode>

The target can temporarily exceed `:keep(n)` by the batch leftover, subsequent
ticks do nothing until the stock drops below the watermark again.

### When a craft can't start

Planning a craft walks the whole recipe tree, so a stocker that can't craft
doesn't keep paying for it. While every Crafting CPU is busy, or every CPU big
enough for the craft, it waits for one of them to free up before planning
again. After a plan fails for another reason (an ingredient is missing
somewhere down the chain, no CPU is big enough), or a craft fails while
running, it waits before planning again: one interval after the first failure,
then twice as long after each failure in a row, up to 30 seconds. The first
craft that finishes resets the wait, and so do `:every` and `:start`. Pulling
from sources still runs every interval.

Missing ingredients and busy CPUs are silent by default, since a stocker
expects them. Add `:verbose()` to see them in the terminal log. A stocker that
has been waiting on busy CPUs for over 60 seconds says so once in the log, even
without `:verbose()`.

### Counting stock on big servers

A stocker counts its stock live on every run. With many stockers that adds up: on
a big ME network AE2 rebuilds its view of the whole inventory on every tick some
stocker runs, and a big chest, drawer or storage controller has every slot read
by every stocker. Server owners can turn this off in the Nodeworks server config,
separately for the two kinds of storage:

- `exactStockerCounts` covers Applied Energistics 2 (ME) storage. What Nodeworks
  itself moves into or out of the network shows in the copy at once.
- `exactStockerCountsOtherStorages` covers every other storage (chests, drawers,
  Sophisticated Storage and so on). Here Nodeworks' own moves show up when the
  copy is next made.

When off, stockers that keep exact items (no tags, wildcards or regex in
`:filter`) share a copy of each storage's contents that is up to
`stockerCountMaxAgeTicks` old (default 20, one second), so a stocker may notice a
drop up to that long late. Before it pulls from its sources or submits a craft,
the stock is counted again live, so nothing is moved or crafted for stock that
has meanwhile arrived. An ME Chest is always counted live, since AE2 hands out a
new view of it on every lookup and a copy of it could never be found again.

Counting doesn't use up a stocker's move time (`maxItemMoveMsPerTickPerNetwork`):
after a slow count, its moves still get their full time. A run on a very big
storage can therefore take the count time plus the move time.

## Example: arrow dispenser with fallback crafting

<LuaCode>
```lua
stocker:ensure("minecraft:arrow")
  :to("trapDispenser")
  :keep(64)
  :batch(16)
  :every(20)
  :start()
```
</LuaCode>

Every second: if the dispenser has fewer than 64 arrows, pull from the pool
first, if still short, craft 16 more. Repeats until the dispenser is full.

## See also

* [Shared preset methods](presets.md#shared-methods) (`:every`, `:start`,
  `:stop`, `:isRunning`).
* [Importer](importer.md) for continuous A-to-B movement without a level goal.
* [Network:craft](network.md#craft) for the underlying craft primitive.
