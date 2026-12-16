---
navigation:
  parent: items-blocks/index.md
  icon: instruction_set
  title: Recipe Sets
categories:
  - autocrafting
  - requires_controller
description: stores crafting recipes for [autocrafting](../nodeworks-mechanics/autocrafting.md)
item_ids:
- nodeworks:instruction_set
- nodeworks:processing_set
---

# Recipe Sets

There are two types of recipe sets that are used to store crafting recipes used
in [autocrafting](../nodeworks-mechanics/autocrafting.md).

Recipes Sets are template items that store a single recipe for the
[autocrafting](../nodeworks-mechanics/autocrafting.md) system to carry out. Each
Set is authored in its own GUI, then dropped into a matching [Storage Block](./storage_blocks.md)

Two flavors exist, covering two kinds of recipes:

- **Instruction Set:** vanilla 3x3 crafting recipes (shaped and shapeless)
- **Processing Set:** everything else (smelting, modded machines, multi-output processes, anything with a timeout)

---

## Instruction Set

<ItemImage scale="4" id="instruction_set" />

A 3x3 crafting template. Anything that works in a vanilla crafting table works here.

### Creating a recipe

Right-click to open. Click a ghost slot with an item in hand to pin a ghost
copy there (no inventory consumption), click an empty slot again to clear.
The result slot auto-fills whenever the pattern matches a known crafting
recipe. **Clear All** resets the grid.

The GUI also has a **tag substitutions** toggle. When on (the default),
the recipe accepts any item from the same tag as the pinned ingredient,
so an oak plank slot will happily use birch, spruce, or anything else in
`#minecraft:planks`. Turn it off to lock the recipe to exact item ids.

Below it sits the **Metadata** toggle:

- **Metadata: Exact** (the default, and how older Sets read): an ingredient
  only takes copies whose data matches. A plain ingredient takes plain or worn
  copies, so enchanted, renamed or otherwise changed items stay in storage.
- **Metadata: Any**: an ingredient takes any copy of its item, whatever data it
  carries. Use it when a mod puts data on every item, like stats on seeds. Data
  the recipe itself needs, like a patterned banner, still has to match. Each
  copy keeps its data: the recipe gets the real item, a result the recipe gives
  data to keeps it, and a craft that fails hands every copy back unchanged. The
  CPU takes plain copies first. Each kind of copy with different data uses one of
  the CPU's buffer types, and the craft is checked against that before it starts.

> **Tip:** JEI's **(+)** recipe-transfer button works on this GUI so you can pick any crafting
> recipe in JEI and hit (+) to fill the grid in one step

### Deploying it

Drop the filled Set into an <ItemLink id="instruction_storage" />. Adjacent
Instruction Storages form a cluster. Every Set in the cluster is visible to
the CPU as long as *any* block in the cluster is on the network.

---

## Processing Set

<ItemImage scale="4" id="processing_set" />

A freeform recipe with up to 9 inputs and 3 outputs, plus an optional
per-craft timeout. Use it for anything the 3×3 grid can't express (smelting,
blasting, modded machine recipes, multi-output processes, or anything where
*"N ticks elapse before the output appears"*)

### Creating a recipe

Right-click to open. The GUI has:

- **Input grid**: (3×3) ghost slots for any inputs, in any position.
- **Output column**: (3 slots) ghost slots for outputs.
- **Timeout field**: 0–999 ticks (0 = no timeout). `+` and `-` buttons step by 20, shift-click steps by 100.
- **Serial toggle**: when on, the CPU won't run this recipe in parallel with
  itself.
- **Substitutions toggle**: when on, an input filled from a tag recipe (its
  slot cycles through the tag's members) accepts any item in that tag. Item
  data (enchantments, names) is left to the Metadata toggle. Off locks the recipe
  to the exact items shown.
- **Metadata toggle**: **Exact** (the default, and how older Sets read) matches
  each input's data exactly. **Any** matches every input by item alone, whatever
  data a copy carries, and hands the machine the real items. Worn copies are
  never used. When the copies differ too much for one handler call to take each
  input from a single kind, the CPU runs the recipe one batch per call.
- **Clear All**: resets everything.
- **Tag field**: an optional word such as `smelting` that groups this recipe
  with others. A [Multi-Processing Handler](./multi_processing_handler.md#tags-mode)
  in Tags mode handles every Set carrying its tag. Each Set has at most
  one tag, empty means none. See [Recipe tags](#recipe-tags).

Per-slot counts are adjusted by scrolling over a filled slot (scroll up +1,
scroll down -1, scroll down at 1 clears).

Right-click a filled output slot with an empty cursor to mark it **optional**
(shown by a `?` badge). Use it for chance by-products, like a sag mill's bonus
dusts. A job only waits for the guaranteed outputs. Optional ones go straight
to network storage whenever they show up. If the bonus is an extra copy of the
main output, every copy counts toward the guaranteed count first and the rest go
to storage. The CPU never plans a craft for an optional output, so every set
keeps at least one guaranteed output. The editor won't mark the last one.

Crafts whose outputs come out of the same block, from one CPU or several, never
take each other's outputs. Whatever comes out of that block is shared between them,
oldest craft first, and anything none of them needs goes to network storage.

JEI's (+) marks chance outputs for you when the mod's recipe records a
chance per output. Mods that don't record one need the mark set by hand.

> **Tip:** JEI's **(+)** works here too, and it's *universal*. Any recipe category JEI
> knows about (smelting / blasting / modded) is fair game. An input JEI shows several
> items for, like the sand types in `#minecraft:smelts_to_glass`, is recorded as that
> tag, so with Substitutions on the recipe uses whichever member you have or can craft.

### Recipe tags

Tags are your own words, written in lowercase letters, digits, `_` and `-`
(`Smelting` is stored as `smelting`). While you type, the field suggests the
tags already used on a network, so `sm` offers `smelting` and you don't have
to spell it out. Pick one with the mouse, the arrow keys and Enter, or Tab.
To start a new tag, type it and press **+**.

The suggestions come from the network your
<ItemLink id="portable_inventory_terminal" /> is linked to. Carry one in your
inventory or its Curios slot, with a Link Crystal for a network in range. With
none, a **?** next to the **+** says so, and you can still type any tag.
Tags on Processing Sets in your inventory are suggested too, with or without a
terminal, so a stack of new Sets can share a tag before any goes into storage.

Changing a Set's tag doesn't change the recipe itself, so Handlers bound to the
recipe keep it.

### Deploying it

Drop the filled Set into a <ItemLink id="processing_storage" />. Like
Instruction Storage, adjacent Processing Storages form a cluster. The CPU
coordinates with whichever external machine actually carries out the recipe.

## Recipes

<Row>
    <RecipeFor id="instruction_set" />
    <RecipeFor id="processing_set" />
</Row>