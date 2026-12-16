package damien.nodeworks.card

/**
 * Rules for a Processing Set's recipe tag: the one player-chosen word, such as
 * `smelting`, that a Multi-Processing Handler in tag mode handles every set by. Free
 * of Minecraft so it can be tested.
 *
 * A tag is stored the way [normalize] leaves it, so "Smelting " and "smelting" are
 * the same tag and a handler never misses a set over spelling.
 */
object RecipeTags {
    /** Long enough for `ore_processing_tier_2`, short enough for one GUI row. */
    const val MAX_LENGTH = 24

    /** Suggestions the editor's dropdown lists at most. */
    const val MAX_SUGGESTIONS = 64

    /** Lowercase letters, digits, `_` and `-`, at most [MAX_LENGTH] long. Spaces turn
     *  into `_`, anything else is dropped. Empty means no tag. */
    fun normalize(raw: String): String {
        val out = StringBuilder()
        for (c in raw.trim().lowercase()) {
            if (out.length >= MAX_LENGTH) break
            when {
                c in 'a'..'z' || c in '0'..'9' || c == '_' || c == '-' -> out.append(c)
                c == ' ' -> if (out.isNotEmpty() && out.last() != '_') out.append('_')
            }
        }
        return out.toString().trimEnd('_')
    }

    /** The dropdown's entries for what the player has typed: tags that start with it
     *  first, then tags that contain it, each alphabetical. The exact text itself is
     *  left out, there is nothing to pick. */
    fun suggest(known: Collection<String>, typed: String): List<String> {
        val query = normalize(typed)
        val distinct = known.asSequence().filter { it.isNotEmpty() && it != query }.distinct().sorted().toList()
        if (query.isEmpty()) return distinct
        val starts = distinct.filter { it.startsWith(query) }
        val contains = distinct.filter { !it.startsWith(query) && it.contains(query) }
        return starts + contains
    }
}
