package dev.insight.review

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import dev.insight.model.reviewFingerprint

/** Evidence keyed review marks in project workspace state. One operation changes only its targeted keys. */
@Service(Service.Level.PROJECT)
@State(name = ReviewedMarkStore.STATE_NAME, storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class ReviewedMarkStore : PersistentStateComponent<ReviewedMarkStore.SavedState> {
    class Scope {
        var slot: String = ""
        var keys: MutableList<String> = mutableListOf()
    }

    class SavedState {
        var scopes: MutableList<Scope> = mutableListOf()

        /** Whether the marks once kept in the review cache have been imported; the cache is regenerable afterwards. */
        var legacyImported: Boolean = false

        /** Scopes edited during a pending migration and the keys explicitly unmarked in them. */
        var pendingRemovals: MutableList<Scope> = mutableListOf()
    }

    /** Saved scopes and the marks across them. */
    data class Summary(
        val scopes: Int,
        val marks: Int,
    )

    companion object {
        const val STATE_NAME = "InsightReviewedMarks"
    }

    /** Marks by scope fingerprint, `reviewFingerprint(slot)`. */
    private val scopes = HashMap<String, MutableSet<String>>()
    private val pendingRemovals = HashMap<String, MutableSet<String>>()
    private var legacyImported = false

    @get:Synchronized
    val isLegacyImported: Boolean get() = legacyImported

    fun keys(slot: String): Set<String> = keys(slot, emptySet())

    @Synchronized
    internal fun keys(
        slot: String,
        legacy: Set<String>,
    ): Set<String> {
        if (slot.isEmpty()) return emptySet()
        val fingerprint = reviewFingerprint(slot)
        val saved = scopes[fingerprint]
        val removed = pendingRemovals[fingerprint]
        return when {
            legacyImported -> saved?.toSet().orEmpty()
            removed != null -> saved.orEmpty() + (legacy - removed)
            else -> saved?.toSet() ?: legacy
        }
    }

    fun set(
        slot: String,
        keys: List<String>,
        reviewed: Boolean,
    ) = set(slot, keys, reviewed, mergeLegacy = false)

    @Synchronized
    internal fun set(
        slot: String,
        keys: List<String>,
        reviewed: Boolean,
        mergeLegacy: Boolean,
    ) {
        if (slot.isEmpty() || keys.isEmpty()) return
        val fingerprint = reviewFingerprint(slot)
        val trackLegacy = mergeLegacy && !legacyImported && (fingerprint !in scopes || fingerprint in pendingRemovals)
        val saved = scopes.getOrPut(fingerprint) { LinkedHashSet() }
        if (reviewed) saved.addAll(keys) else saved.removeAll(keys.toSet())
        if (trackLegacy) {
            val removed = pendingRemovals.getOrPut(fingerprint) { LinkedHashSet() }
            if (reviewed) removed.removeAll(keys.toSet()) else removed.addAll(keys)
        }
    }

    /**
     * One-shot import by scope fingerprint. A scope already in the store wins, except when its edits were captured
     * while migration was pending. In that case only the edited keys override the legacy marks.
     */
    @Synchronized
    fun importLegacyMarks(legacy: Map<String, Set<String>>) {
        if (legacyImported) return
        for ((scope, keys) in legacy) {
            val removed = pendingRemovals[scope]
            if (removed != null) {
                scopes.getValue(scope).addAll(keys - removed)
            } else if (keys.isNotEmpty()) {
                scopes.putIfAbsent(scope, LinkedHashSet(keys))
            }
        }
        pendingRemovals.clear()
        legacyImported = true
    }

    @Synchronized
    fun summary(): Summary = Summary(scopes.size, scopes.values.sumOf { it.size })

    /** Clears every mark. Legacy marks count as imported and cleared too, so they never come back. */
    @Synchronized
    fun clear() {
        scopes.clear()
        pendingRemovals.clear()
        legacyImported = true
    }

    @Synchronized
    override fun getState(): SavedState =
        SavedState().apply {
            legacyImported = this@ReviewedMarkStore.legacyImported
            scopes = savedScopes(this@ReviewedMarkStore.scopes)
            pendingRemovals = savedScopes(this@ReviewedMarkStore.pendingRemovals)
        }

    @Synchronized
    override fun loadState(state: SavedState) {
        scopes.clear()
        pendingRemovals.clear()
        legacyImported = state.legacyImported
        state.scopes.forEach { scope ->
            if (scope.slot.isNotEmpty()) scopes.getOrPut(scope.slot) { LinkedHashSet() }.addAll(scope.keys)
        }
        if (!legacyImported) {
            state.pendingRemovals.forEach { scope ->
                if (scope.slot in scopes) pendingRemovals.getOrPut(scope.slot) { LinkedHashSet() }.addAll(scope.keys)
            }
        }
    }

    private fun savedScopes(values: Map<String, Set<String>>) =
        values.entries
            .sortedBy { it.key }
            .map { (slot, keys) ->
                Scope().apply {
                    this.slot = slot
                    this.keys = keys.sorted().toMutableList()
                }
            }.toMutableList()
}
