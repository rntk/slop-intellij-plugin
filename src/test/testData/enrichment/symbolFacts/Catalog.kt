package sample

/** Keeps the known entries and looks them up by name. */
@Suppress("unused")
class Catalog(initial: List<Entry> = emptyList()) {
    /** Every entry, in insertion order. */
    val entries: MutableList<Entry> = initial.toMutableList()

    /** Adds [entry] unless one with the same name exists. */
    fun add(entry: Entry): Boolean {
        if (findByName(entry.name) != null) return false
        entries += entry
        return true
    }

    /** Finds the entry with the given name. */
    fun findByName(name: String): Entry? = entries.firstOrNull { it.name == name }

    fun total(): Int = entries.sumOf { it.quantity }
}
