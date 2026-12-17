package dev.insight.review.constructs

/** Check state of a [ConstructCategory] in the kind chooser, derived from which of its kinds are selected. */
enum class CategoryCheckState { CHECKED, PARTIAL, UNCHECKED }

/** Returns whether all, some, or none of [category]'s kinds are in [selection]. */
fun categoryCheckState(
    category: ConstructCategory,
    selection: Set<ConstructKind>,
): CategoryCheckState {
    val selected = category.kinds.count { it in selection }
    return when (selected) {
        0 -> CategoryCheckState.UNCHECKED
        category.kinds.size -> CategoryCheckState.CHECKED
        else -> CategoryCheckState.PARTIAL
    }
}

/**
 * Toggles a whole [category]: a fully checked category becomes unchecked; a partial or unchecked one becomes fully
 * checked. Kinds of other categories are kept.
 */
fun toggleCategory(
    selection: Set<ConstructKind>,
    category: ConstructCategory,
): Set<ConstructKind> = withCategory(selection, category, categoryCheckState(category, selection) != CategoryCheckState.CHECKED)

/** Selects ([checked]) or clears every kind of [category], keeping kinds of other categories. */
fun withCategory(
    selection: Set<ConstructKind>,
    category: ConstructCategory,
    checked: Boolean,
): Set<ConstructKind> = if (checked) selection + category.kinds else selection - category.kinds.toSet()

/** Adds or removes [kind] from [selection]. */
fun toggleKind(
    selection: Set<ConstructKind>,
    kind: ConstructKind,
): Set<ConstructKind> = if (kind in selection) selection - kind else selection + kind

/**
 * Short button text for [selection]: "All constructs", "No constructs", fully selected category names joined with
 * ", " when the selection is exactly a union of categories, a single kind's label, or "N kinds".
 */
fun constructSelectionSummary(selection: Set<ConstructKind>): String {
    if (selection.isEmpty()) return "No constructs"
    if (selection.containsAll(ConstructKind.entries)) return "All constructs"
    val states = ConstructCategory.entries.associateWith { categoryCheckState(it, selection) }
    if (states.values.none { it == CategoryCheckState.PARTIAL }) {
        return states.filterValues { it == CategoryCheckState.CHECKED }.keys.joinToString(", ") { it.label }
    }
    if (selection.size == 1) return selection.single().label
    return "${selection.size} kinds"
}

/** Kind label with its scan count, e.g. "Loop (12)". */
fun constructKindLabel(
    kind: ConstructKind,
    counts: Map<ConstructKind, Int>,
): String = "${kind.label} (${counts[kind] ?: 0})"

/** Category label with the summed count of its kinds, e.g. "Control flow (40)". */
fun constructCategoryLabel(
    category: ConstructCategory,
    counts: Map<ConstructKind, Int>,
): String = "${category.label} (${category.kinds.sumOf { counts[it] ?: 0 }})"

/** Kind labels of [selection] in declaration order, for export metadata; null when every kind is selected. */
fun selectedKindLabels(selection: Set<ConstructKind>?): List<String>? =
    selection
        ?.takeUnless { it.containsAll(ConstructKind.entries) }
        ?.let { kinds -> ConstructKind.entries.filter { it in kinds }.map { it.label } }
