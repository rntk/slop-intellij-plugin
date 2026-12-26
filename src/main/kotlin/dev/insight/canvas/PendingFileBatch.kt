package dev.insight.canvas

/** A card with the source it shows, which is null while that is not built. */
internal typealias PendingParent = Pair<CanvasCard, CanvasSource?>

/** What the canvas held when a load of pending files began, by normalized path. Taken on the EDT. */
internal class PendingSnapshot(
    val selected: List<CanvasPendingFile>,
    val pendingParents: Map<String, String?>,
    val openPaths: Set<String>,
    val loadedByPath: Map<String, PendingParent>,
    val rootCardAndSource: PendingParent,
)

/** The outcome of building the card of one pending file. */
internal sealed interface PendingCard {
    class Built(
        val card: CanvasCard,
        val source: CanvasSource,
    ) : PendingCard

    /** The file could not be analyzed now; it stays pending and ends the load. */
    class Retry(
        val error: String,
    ) : PendingCard
}

/**
 * Builds the cards of the files of one [snapshot], in order, each under the card of its nearest ancestor. [find] returns
 * null for a file that cannot be shown. What was built is kept here until the caller adds it to the canvas.
 */
internal class PendingFileBatch<F : Any>(
    private val snapshot: PendingSnapshot,
    private val normalizePath: (String) -> String,
    private val find: suspend (String) -> F?,
    private val build: suspend (CanvasPendingFile, F, PendingParent) -> PendingCard,
) {
    private val createdByPath = HashMap<String, Pair<CanvasCard, CanvasSource>>()

    val cards = mutableListOf<CanvasCard>()
    val sources = LinkedHashMap<String, CanvasSource>()

    /** Entries that are no longer pending: built, already open or unavailable. */
    val consumed = HashSet<CanvasPendingFile>()
    val unavailable = mutableListOf<String>()
    var retryableError: String? = null
        private set

    suspend fun run(onProgress: suspend (Int, Int) -> Unit) {
        for ((index, entry) in snapshot.selected.withIndex()) {
            onProgress(index + 1, snapshot.selected.size)
            val entryPath = normalizePath(entry.filePath)
            if (entryPath in snapshot.openPaths) {
                consumed += entry
                continue
            }
            val file = find(entry.filePath)
            if (file == null) {
                consumed += entry
                unavailable += entryPath
                continue
            }
            when (val result = build(entry, file, parentOf(entry, entryPath))) {
                is PendingCard.Retry -> {
                    retryableError = result.error
                    break
                }
                is PendingCard.Built -> {
                    cards += result.card
                    sources[result.card.id] = result.source
                    createdByPath[entryPath] = result.card to result.source
                    consumed += entry
                }
            }
        }
    }

    /** The nearest ancestor that is loaded or was built by this batch; the root when there is none. */
    private fun parentOf(
        entry: CanvasPendingFile,
        entryPath: String,
    ): PendingParent {
        var path = entry.parentPath?.let(normalizePath)
        val seen = hashSetOf(entryPath)
        while (path != null) {
            val found = createdByPath[path] ?: snapshot.loadedByPath[path]
            if (found != null) return found
            if (!seen.add(path)) break
            path = snapshot.pendingParents[path]
        }
        return snapshot.rootCardAndSource
    }
}
