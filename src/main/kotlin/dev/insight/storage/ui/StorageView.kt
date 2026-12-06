package dev.insight.storage.ui

import dev.insight.InsightBundle
import dev.insight.storage.StorageKind
import dev.insight.storage.StorageScope
import dev.insight.storage.StorageSummary
import dev.insight.storage.StoredDataItem
import dev.insight.storage.formatByteSize

/*
 * What the Storage & Data settings page shows and asks, without Swing: filtering, ordering, summary and detail texts,
 * and the confirmation of each delete. The page only wires these to its components.
 */

/** How many items a confirmation message lists before it summarizes the rest. */
private const val PREVIEW_LIMIT = 6

internal enum class StorageFilterCategory(
    private val key: String,
) {
    ALL("storage.filter.all"),
    CURRENT_PROJECT("storage.filter.current.project"),
    IDE_WIDE("storage.filter.ide.wide"),
    OTHER_PROJECTS("storage.filter.other.projects"),
    CACHES("storage.filter.caches"),
    LOGS("storage.filter.logs"),
    SAVED_DATA("storage.filter.saved.data"),
    SETTINGS("storage.filter.settings"),
    ;

    val label: String get() = InsightBundle.message(key)

    override fun toString(): String = label

    fun matches(item: StoredDataItem): Boolean =
        when (this) {
            ALL -> true
            CURRENT_PROJECT -> item.scope == StorageScope.CURRENT_PROJECT
            IDE_WIDE -> item.scope == StorageScope.IDE_WIDE
            OTHER_PROJECTS -> item.scope == StorageScope.OTHER_PROJECT
            CACHES -> item.kind == StorageKind.CACHE
            LOGS -> item.kind == StorageKind.LOG
            SAVED_DATA -> item.kind == StorageKind.SAVED_DATA || item.kind == StorageKind.USER_FILES
            SETTINGS -> item.kind == StorageKind.SETTINGS || item.kind == StorageKind.PREFERENCE
        }
}

/** The items in [category] whose name, location, description, scope or kind contains [query], ignoring case. */
internal fun filterItems(
    items: List<StoredDataItem>,
    query: String,
    category: StorageFilterCategory,
): List<StoredDataItem> {
    val needle = query.trim()
    return items.filter { item ->
        category.matches(item) &&
            (
                needle.isEmpty() ||
                    listOf(item.name, item.location, item.description, item.scope.label, item.kind.label)
                        .any { it.contains(needle, ignoreCase = true) }
            )
    }
}

/** Largest first; unmeasured items last; then by scope and name so equal sizes keep a stable order. */
internal fun sortItems(items: List<StoredDataItem>): List<StoredDataItem> =
    items.sortedWith(compareByDescending<StoredDataItem> { it.sizeBytes ?: -1L }.thenBy { it.scope.ordinal }.thenBy { it.name })

internal fun summaryText(summary: StorageSummary): String =
    buildList {
        add(InsightBundle.message("storage.summary.total", formatByteSize(summary.totalBytes), summary.itemCount))
        if (summary.cacheBytes > 0L) add(InsightBundle.message("storage.summary.caches", formatByteSize(summary.cacheBytes)))
        if (summary.logBytes > 0L) add(InsightBundle.message("storage.summary.logs", formatByteSize(summary.logBytes)))
        if (summary.savedBytes > 0L) add(InsightBundle.message("storage.summary.saved", formatByteSize(summary.savedBytes)))
    }.joinToString(" · ")

/** The size column text: a byte size, or a dash when the item was not measured. */
internal fun sizeText(bytes: Long?): String = bytes?.takeIf { it >= 0L }?.let(::formatByteSize) ?: "—"

/** What the inspector and its buttons show for a selection. */
internal data class SelectionDetails(
    val title: String,
    val description: String,
    val details: String,
    val deleteText: String,
    val canDelete: Boolean,
    val canReveal: Boolean,
    val opensSettings: Boolean,
)

internal fun selectionDetails(selected: List<StoredDataItem>): SelectionDetails {
    val deletable = selected.count { it.canDelete }
    val single = selected.singleOrNull()
    return when {
        selected.isEmpty() ->
            SelectionDetails(
                title = InsightBundle.message("storage.selection.none.title"),
                description = InsightBundle.message("storage.selection.none.description"),
                details = "",
                deleteText = InsightBundle.message("storage.action.delete.selected"),
                canDelete = false,
                canReveal = false,
                opensSettings = false,
            )
        single != null ->
            SelectionDetails(
                title = single.name,
                description = listOf(single.scope.label, single.kind.label, single.description).joinToString(" · "),
                details = single.details,
                deleteText = single.deleteLabel,
                canDelete = single.canDelete,
                canReveal = single.diskPath != null,
                opensSettings = single.opensSettings,
            )
        else ->
            SelectionDetails(
                title = InsightBundle.message("storage.selection.many.title", selected.size),
                description =
                    InsightBundle.message(
                        "storage.selection.many.description",
                        formatByteSize(selected.sumOf { it.sizeBytes ?: 0L }),
                        deletable,
                    ),
                details = selected.joinToString("\n") { "• ${it.name} (${sizeText(it.sizeBytes)}) — ${it.location}" },
                deleteText = InsightBundle.message("storage.action.delete.selected.count", deletable),
                canDelete = deletable > 0,
                canReveal = false,
                opensSettings = false,
            )
    }
}

/** What to ask before a destructive operation. [strong] asks for the warning form, defaulting to Cancel. */
internal data class StorageConfirmation(
    val title: String,
    val message: String,
    val actionText: String,
    val strong: Boolean,
)

/** The items an operation removes, and what to ask first. */
internal data class DeletePlan(
    val targets: List<StoredDataItem>,
    val confirmation: StorageConfirmation,
)

/** Deleting the deletable [selected] items; null when none can be deleted. */
internal fun deletePlan(selected: List<StoredDataItem>): DeletePlan? {
    val targets = selected.filter { it.canDelete }
    if (targets.isEmpty()) return null
    val strong = targets.any { it.requiresStrongConfirm }
    val single = targets.singleOrNull()
    val confirmation =
        if (single != null) {
            StorageConfirmation(
                title = InsightBundle.message("storage.confirm.delete.one.title", single.deleteLabel),
                message =
                    buildString {
                        append(
                            single.sizeBytes?.let {
                                InsightBundle.message(
                                    "storage.confirm.delete.one.sized",
                                    single.deleteLabel,
                                    single.name,
                                    formatByteSize(it),
                                )
                            }
                                ?: InsightBundle.message("storage.confirm.delete.one", single.deleteLabel, single.name),
                        )
                        append("\n\n").append(single.description)
                        if (strong) append("\n\n").append(InsightBundle.message("storage.confirm.strong.one"))
                    },
                actionText = single.deleteLabel,
                strong = strong,
            )
        } else {
            StorageConfirmation(
                title = InsightBundle.message("storage.confirm.delete.many.title"),
                message =
                    buildString {
                        append(
                            InsightBundle.message(
                                "storage.confirm.delete.many",
                                targets.size,
                                formatByteSize(
                                    targets.sumOf {
                                        it.sizeBytes
                                            ?: 0L
                                    },
                                ),
                            ),
                        )
                        append("\n\n").append(preview(targets) { it.name })
                        if (strong) append("\n\n").append(InsightBundle.message("storage.confirm.strong.many"))
                    },
                actionText = InsightBundle.message("storage.action.delete.selected.count", targets.size),
                strong = strong,
            )
        }
    return DeletePlan(targets, confirmation)
}

/** Cleaning every bulk-cleanable cache among [items]; null when there is none. */
internal fun cleanCachesPlan(items: List<StoredDataItem>): DeletePlan? {
    val caches = items.filter { it.isCleanableCache && it.canDelete }
    if (caches.isEmpty()) return null
    val message =
        InsightBundle.message("storage.confirm.clean.caches", caches.size, formatByteSize(caches.sumOf { it.sizeBytes ?: 0L })) +
            "\n\n" + preview(caches) { "${it.name} (${formatByteSize(it.sizeBytes ?: 0L)})" } +
            "\n\n" + InsightBundle.message("storage.confirm.clean.caches.kept")
    val action = InsightBundle.message("storage.action.clean.caches")
    return DeletePlan(
        caches,
        StorageConfirmation(InsightBundle.message("storage.confirm.clean.caches.title"), message, action, strong = false),
    )
}

private fun preview(
    items: List<StoredDataItem>,
    line: (StoredDataItem) -> String,
): String =
    buildString {
        append(items.take(PREVIEW_LIMIT).joinToString("\n") { "• ${line(it)}" })
        if (items.size > PREVIEW_LIMIT) append("\n• ").append(InsightBundle.message("storage.confirm.more", items.size - PREVIEW_LIMIT))
    }

/**
 * The rows of [shown] to select again after a rescan or filter change: those of the [previousIds] still present.
 * Nothing else is selected, so a removed row's selection never moves onto another item that Delete would then hit.
 */
internal fun retainedSelection(
    previousIds: Set<String>,
    shown: List<StoredDataItem>,
): List<Int> = shown.indices.filter { shown[it].id in previousIds }

/** What the table shows when it has no rows. */
internal fun emptyTableText(
    loaded: Boolean,
    scanFailed: Boolean,
    anyItems: Boolean,
): String =
    when {
        !loaded && scanFailed -> ""
        !loaded -> InsightBundle.message("storage.table.scanning")
        !anyItems -> InsightBundle.message("storage.table.empty")
        else -> InsightBundle.message("storage.table.no.match")
    }
