package sample

/** One named item with a quantity. */
data class Entry(val name: String, val quantity: Int = 1) {
    fun describe(): String = "$name x$quantity"
}

fun sampleCatalog(): Catalog = Catalog(listOf(Entry("apple", 3), Entry("pear"))).also { it.add(Entry("plum", 2)) }
