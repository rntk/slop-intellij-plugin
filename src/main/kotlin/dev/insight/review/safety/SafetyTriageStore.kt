package dev.insight.review.safety

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros

/** Why and when a finding was dismissed. */
data class SafetyDismissal(
    val reason: String?,
    val atMillis: Long,
)

/**
 * Dismissed findings by [KeyedFinding.key], in project workspace state; a finding that is not stored is open. Triage is
 * project-wide rather than per review scope, so a false positive stays dismissed in the next review.
 */
@Service(Service.Level.PROJECT)
@State(name = SafetyTriageStore.STATE_NAME, storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class SafetyTriageStore : PersistentStateComponent<SafetyTriageStore.SavedState> {
    class Entry {
        var key: String = ""
        var reason: String = ""
        var atMillis: Long = 0
    }

    class SavedState {
        var dismissed: MutableList<Entry> = mutableListOf()
    }

    data class Summary(
        val dismissed: Int,
        val withReason: Int,
        val lastModifiedMillis: Long?,
    )

    companion object {
        const val STATE_NAME = "InsightSafetyTriage"
    }

    private val dismissed = HashMap<String, SafetyDismissal>()

    /** Dismissing again replaces the reason and time. A blank [reason] counts as none. */
    @Synchronized
    fun dismiss(
        keys: Collection<String>,
        reason: String? = null,
        atMillis: Long = System.currentTimeMillis(),
    ) {
        val dismissal = SafetyDismissal(reason?.trim()?.takeIf { it.isNotEmpty() }, atMillis)
        keys.filter { it.isNotEmpty() }.forEach { dismissed[it] = dismissal }
    }

    @Synchronized
    fun reopen(keys: Collection<String>) {
        keys.forEach(dismissed::remove)
    }

    /** The dismissal of [key]; null when the finding is open. */
    @Synchronized
    fun lookup(key: String): SafetyDismissal? = dismissed[key]

    /** A snapshot of every dismissal, for filtering. */
    @Synchronized
    fun dismissals(): Map<String, SafetyDismissal> = HashMap(dismissed)

    @Synchronized
    fun summary(): Summary =
        Summary(dismissed.size, dismissed.values.count { it.reason != null }, dismissed.values.maxOfOrNull { it.atMillis })

    @Synchronized
    fun clear() = dismissed.clear()

    @Synchronized
    override fun getState(): SavedState =
        SavedState().apply {
            dismissed =
                this@SafetyTriageStore
                    .dismissed.entries
                    .sortedBy { it.key }
                    .map { (key, dismissal) ->
                        Entry().also {
                            it.key = key
                            it.reason = dismissal.reason.orEmpty()
                            it.atMillis = dismissal.atMillis
                        }
                    }.toMutableList()
        }

    @Synchronized
    override fun loadState(state: SavedState) {
        dismissed.clear()
        state.dismissed
            .filter { it.key.isNotEmpty() }
            .forEach { dismissed[it.key] = SafetyDismissal(it.reason.takeIf(String::isNotBlank), it.atMillis) }
    }
}
