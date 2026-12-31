package dev.insight.review.safety

/** Which findings to show by triage. */
enum class SafetyTriageView(
    val label: String,
) {
    OPEN("Open"),
    DISMISSED("Dismissed"),
    ALL("All"),
}

enum class SafetyOrder(
    val label: String,
) {
    SEVERITY("By severity"),
    FILE("By file"),
}

data class SafetyFilter(
    val sources: Set<SafetySource> = SafetySource.entries.toSet(),
    val severities: Set<SafetySeverity> = SafetySeverity.entries.toSet(),
    val triage: SafetyTriageView = SafetyTriageView.OPEN,
    /** Hides findings known to be on unchanged lines. Those where this is unknown, as in a code review, stay. */
    val changedOnly: Boolean = false,
    /** Words that must all occur in the title, detail, rule, path or origin, ignoring case. */
    val search: String = "",
    /** Only findings of these files; null for every file. */
    val files: Set<String>? = null,
    val order: SafetyOrder = SafetyOrder.SEVERITY,
)

/**
 * The severities at or above [minimum]. UNRATED is not on the scale, since a tool that gave no severity may have found
 * something critical, so it stays unless the caller turns [includeUnrated] off.
 */
fun severitiesAtLeast(
    minimum: SafetySeverity,
    includeUnrated: Boolean = true,
): Set<SafetySeverity> =
    SafetySeverity.entries
        .filter { if (it == SafetySeverity.UNRATED) includeUnrated else it <= minimum }
        .toSet()

/** A finding with its triage; [dismissal] is null while it is open. */
data class TriagedFinding(
    val keyed: KeyedFinding,
    val dismissal: SafetyDismissal? = null,
) {
    val key: String get() = keyed.key
    val finding: SafetyFinding get() = keyed.finding
}

/** How many findings each filter choice would show, with the other facets of the filter and the search unchanged. */
data class SafetyFacetCounts(
    val sources: Map<SafetySource, Int>,
    val severities: Map<SafetySeverity, Int>,
    val triage: Map<SafetyTriageView, Int>,
    val changedOnly: Int,
)

data class SafetyFiltered(
    val items: List<TriagedFinding>,
    val counts: SafetyFacetCounts,
    /** Findings before filtering. */
    val total: Int,
)

fun filterSafetyFindings(
    findings: List<KeyedFinding>,
    dismissals: Map<String, SafetyDismissal>,
    filter: SafetyFilter = SafetyFilter(),
): SafetyFiltered {
    val terms = filter.search.split(Regex("\\s+")).filter { it.isNotEmpty() }
    val searched =
        findings
            .map { TriagedFinding(it, dismissals[it.key]) }
            .filter { (filter.files == null || it.finding.location.path in filter.files) && matches(it.finding, terms) }

    fun source(item: TriagedFinding) = item.finding.source in filter.sources

    fun severity(item: TriagedFinding) = item.finding.severity in filter.severities

    fun triage(
        item: TriagedFinding,
        view: SafetyTriageView = filter.triage,
    ) = view == SafetyTriageView.ALL || (item.dismissal != null) == (view == SafetyTriageView.DISMISSED)

    fun changed(item: TriagedFinding) = item.finding.onChangedLine != false

    fun changedChoice(item: TriagedFinding) = !filter.changedOnly || changed(item)

    val bySource = searched.filter { severity(it) && triage(it) && changedChoice(it) }.groupingBy { it.finding.source }.eachCount()
    val bySeverity = searched.filter { source(it) && triage(it) && changedChoice(it) }.groupingBy { it.finding.severity }.eachCount()
    val beforeTriage = searched.filter { source(it) && severity(it) && changedChoice(it) }
    val counts =
        SafetyFacetCounts(
            SafetySource.entries.associateWith { bySource[it] ?: 0 },
            SafetySeverity.entries.associateWith { bySeverity[it] ?: 0 },
            SafetyTriageView.entries.associateWith { view -> beforeTriage.count { triage(it, view) } },
            searched.count { source(it) && severity(it) && triage(it) && changed(it) },
        )
    val items = searched.filter { source(it) && severity(it) && triage(it) && changedChoice(it) }
    return SafetyFiltered(items.sortedWith(comparator(filter.order)), counts, findings.size)
}

private fun matches(
    finding: SafetyFinding,
    terms: List<String>,
): Boolean {
    if (terms.isEmpty()) return true
    val fields = listOf(finding.title, finding.detail, finding.rule, finding.location.path, finding.origin)
    return terms.all { term -> fields.any { it.contains(term, ignoreCase = true) } }
}

private fun comparator(order: SafetyOrder): Comparator<TriagedFinding> {
    val severity = compareBy<TriagedFinding> { it.finding.severity }
    val place =
        compareBy<TriagedFinding>(
            { it.finding.location.path },
            {
                it.finding.location.lines
                    ?.first ?: 0
            },
            { it.finding.location.side },
        )
    val primary = if (order == SafetyOrder.SEVERITY) severity.then(place) else place.then(severity)
    return primary.thenBy { it.finding.source }.thenBy { it.finding.rule }.thenBy { it.key }
}
