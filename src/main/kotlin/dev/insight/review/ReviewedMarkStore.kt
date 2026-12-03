package dev.insight.review

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros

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
    }

    /** Saved scopes and the marks across them. */
    data class Summary(val scopes: Int, val marks: Int)

    companion object {
        const val STATE_NAME = "InsightReviewedMarks"
    }

    /** Marks by scope fingerprint, `reviewFingerprint(slot)`. */
    private val scopes = HashMap<String, MutableSet<String>>()
    private var legacyImported = false

    @get:Synchronized
    val isLegacyImported: Boolean get() = legacyImported

    @Synchronized
    fun keys(slot: String): Set<String> = if (slot.isEmpty()) emptySet() else scopes[reviewFingerprint(slot)]?.toSet().orEmpty()

    @Synchronized
    fun set(slot: String, keys: List<String>, reviewed: Boolean) {
        if (slot.isEmpty() || keys.isEmpty()) return
        val saved = scopes.getOrPut(reviewFingerprint(slot)) { LinkedHashSet() }
        if (reviewed) saved.addAll(keys) else saved.removeAll(keys.toSet())
    }

    /**
     * One-shot import of the marks the review cache used to keep, by scope fingerprint. A scope already in the store wins,
     * since its marks are newer. Later calls do nothing.
     */
    @Synchronized
    fun importLegacyMarks(legacy: Map<String, Set<String>>) {
        if (legacyImported) return
        legacy.forEach { (scope, keys) -> if (keys.isNotEmpty()) scopes.putIfAbsent(scope, LinkedHashSet(keys)) }
        legacyImported = true
    }

    @Synchronized
    fun summary(): Summary = Summary(scopes.size, scopes.values.sumOf { it.size })

    /** Clears every mark. Legacy marks count as imported and cleared too, so they never come back. */
    @Synchronized
    fun clear() {
        scopes.clear()
        legacyImported = true
    }

    @Synchronized
    override fun getState(): SavedState = SavedState().apply {
        legacyImported = this@ReviewedMarkStore.legacyImported
        scopes = this@ReviewedMarkStore.scopes.entries.sortedBy { it.key }.map { (slot, keys) ->
            Scope().apply { this.slot = slot; this.keys = keys.sorted().toMutableList() }
        }.toMutableList()
    }

    @Synchronized
    override fun loadState(state: SavedState) {
        scopes.clear()
        legacyImported = state.legacyImported
        state.scopes.forEach { scope ->
            if (scope.slot.isNotEmpty()) scopes.getOrPut(scope.slot) { LinkedHashSet() }.addAll(scope.keys)
        }
    }
}
