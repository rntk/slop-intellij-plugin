package dev.insight.linkedtext

/** A path under its distinct key in a [ReportPathTable]. */
internal data class ResolvedEntry(
    val key: String,
    val absolutePath: String?,
    val inReviewScope: Boolean,
)

/**
 * The lookup tables over one kind of indexed path, files or directories. Keys are relative paths; [renamed] are the paths
 * that several roots share, whose entries are indexed under longer, root-qualified keys instead. The lists of [lower],
 * [byName] and [lowerByName] are ordered from most to least likely.
 */
internal class ReportPathTable private constructor(
    val renamed: Set<String>,
    private val exact: Map<String, String>,
    private val lower: Map<String, List<String>>,
    private val byName: Map<String, List<String>>,
    private val lowerByName: Map<String, List<String>>,
    private val exactAbs: Map<String, String>,
    private val lowerAbs: Map<String, List<String>>,
    private val absByKey: Map<String, String>,
) {
    val size: Int get() = exact.size

    operator fun contains(key: String): Boolean = key in exact

    /** The captured absolute path for the indexed [key], if known. */
    fun absolutePathFor(key: String): String? = absByKey[key]

    /** The key indexed for exactly this absolute path. */
    fun keyForAbsolute(absolutePath: String): String? = exactAbs[absolutePath]

    fun sameEntries(other: ReportPathTable): Boolean =
        exact.size == other.exact.size && exact.keys == other.exact.keys && absByKey == other.absByKey

    /** [key] itself, or else the keys that differ from it only in case. */
    fun lookup(key: String): List<String>? = lookupExactOrLower(key, exact, lower)

    /** Like [lookup], by absolute path. */
    fun lookupAbsolute(absolutePath: String): List<String>? = lookupExactOrLower(absolutePath, exactAbs, lowerAbs)

    /** The key equal to [key], case included. */
    fun exactKey(key: String): String? = exact[key]

    /** The keys ending in the segments of [path], preferring those that match its case. */
    fun bySuffix(path: String): List<String> {
        val name = path.substringAfterLast('/')
        val nested = '/' in path
        val exactMatches = byName[name].orEmpty().filter { !nested || it.endsWith("/$path") }
        if (exactMatches.isNotEmpty()) return exactMatches
        return lowerByName[name.lowercase()].orEmpty().filter { !nested || it.endsWith("/$path", ignoreCase = true) }
    }

    /**
     * This table plus [keys], none indexed here, with the absolute path of those in [paths] that have one. Candidates that
     * differ from existing ones only in case or folder are sorted by [order]; the rest keep the order of [keys]. The result
     * shares this table's maps.
     */
    fun overlaid(
        keys: Collection<String>,
        paths: Map<String, String?>,
        order: Comparator<String>,
    ): ReportPathTable {
        val keepFirst = { old: String, _: String -> old }
        val mergeKeys = { old: List<String>, added: List<String> -> (old + added).distinct() }
        val mergeSorted = { old: List<String>, added: List<String> -> (old + added).sortedWith(order) }
        val abs = LinkedHashMap<String, String>().apply { for ((key, path) in paths) if (path != null) put(key, path) }
        val keysByAbs = LinkedHashMap<String, String>().apply { for ((key, path) in abs) putIfAbsent(path, key) }
        return ReportPathTable(
            renamed,
            UnionMap(exact, keys.associateBy { it }),
            UnionMap(lower, keys.groupBy { it.lowercase() }, mergeSorted),
            UnionMap(byName, keys.groupBy { it.substringAfterLast('/') }, mergeSorted),
            UnionMap(lowerByName, keys.groupBy { it.substringAfterLast('/').lowercase() }, mergeSorted),
            UnionMap(exactAbs, keysByAbs, keepFirst),
            UnionMap(lowerAbs, abs.keys.groupBy { abs.getValue(it).lowercase() }, mergeKeys),
            UnionMap(absByKey, abs, keepFirst),
        )
    }

    companion object {
        /** Indexes [entries], whose keys are already distinct per path, with candidates sorted by [order]. */
        fun of(
            entries: List<ResolvedEntry>,
            renamed: Set<String>,
            order: Comparator<String>,
        ): ReportPathTable {
            val sorted = entries.map { it.key }.distinct().sortedWith(order)
            val absByKey = LinkedHashMap<String, String>()
            val exactAbs = LinkedHashMap<String, String>()
            val lowerAbs = LinkedHashMap<String, MutableList<String>>()
            for (entry in entries) {
                val abs = entry.absolutePath ?: continue
                absByKey.putIfAbsent(entry.key, abs)
                exactAbs.putIfAbsent(abs, entry.key)
                lowerAbs.getOrPut(abs.lowercase()) { mutableListOf() }.let { list ->
                    if (entry.key !in list) list += entry.key
                }
            }
            return ReportPathTable(
                renamed,
                sorted.associateBy { it },
                sorted.groupBy { it.lowercase() },
                sorted.groupBy { it.substringAfterLast('/') },
                sorted.groupBy { it.substringAfterLast('/').lowercase() },
                exactAbs,
                lowerAbs,
                absByKey,
            )
        }

        private fun lookupExactOrLower(
            key: String,
            exact: Map<String, String>,
            lower: Map<String, List<String>>,
        ): List<String>? {
            exact[key]?.let { return listOf(it) }
            return lower[key.lowercase()]?.takeIf { it.isNotEmpty() }
        }
    }
}

/**
 * Read-only view of [base] with [extra] entries added, without copying [base]. A key in both maps to [merge] of the two
 * values, or to the [extra] value without [merge]. Lookups cost what [base]'s do; iterating builds the union once.
 */
private class UnionMap<V : Any>(
    private val base: Map<String, V>,
    private val extra: Map<String, V>,
    private val merge: ((V, V) -> V)? = null,
) : AbstractMap<String, V>() {
    override val entries: Set<Map.Entry<String, V>> by lazy {
        LinkedHashMap(base).apply { for ((key, value) in extra) put(key, this@UnionMap[key] ?: value) }.entries
    }

    override val size: Int get() = base.size + extra.keys.count { it !in base }

    override fun containsKey(key: String): Boolean = key in extra || key in base

    override fun get(key: String): V? {
        val added = extra[key] ?: return base[key]
        val old = base[key] ?: return added
        return merge?.invoke(old, added) ?: added
    }
}
