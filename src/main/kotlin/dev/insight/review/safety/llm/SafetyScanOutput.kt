package dev.insight.review.safety.llm

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import dev.insight.llm.clipLine
import dev.insight.llm.jsonText
import dev.insight.llm.parseJsonObjectLeniently
import dev.insight.model.sourceLines
import dev.insight.review.LineSide
import dev.insight.review.safety.SafetyEvidence
import dev.insight.review.safety.SafetyFinding
import dev.insight.review.safety.SafetyLocation
import dev.insight.review.safety.SafetyProblem
import dev.insight.review.safety.SafetySeverity
import dev.insight.review.safety.SafetySource

/** A finding as the model wrote it. [rows] is null when it cites none or they make no range. */
internal data class SafetyClaim(
    val path: String,
    val rows: IntRange?,
    /** The rows are line numbers of a whole file that a tool showed, not rows of the evidence. */
    val fileLines: Boolean,
    val category: SafetyCategory,
    val severity: SafetySeverity,
    val title: String,
    val detail: String,
    val suggestion: String?,
)

/** An answer with a findings list. [errors] name fields that do not follow the format; the claims then use fallbacks. */
internal class SafetyAnswer(
    val claims: List<SafetyClaim>,
    val errors: List<String>,
)

/** Null unless [text] holds an object with a findings list: an answer without one must not pass for "nothing found". */
internal fun parseSafetyAnswer(text: String): SafetyAnswer? {
    val items = parseJsonObjectLeniently(text)?.get("findings")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
    val errors = mutableListOf<String>()
    return SafetyAnswer(items.mapIndexed { index, item -> claim(item, "finding ${index + 1}", errors) }, errors)
}

private fun claim(
    item: JsonElement,
    label: String,
    errors: MutableList<String>,
): SafetyClaim {
    val json =
        item.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject().also {
            it.addProperty("detail", item.toString())
        }

    fun text(name: String): String {
        val value = json.jsonText(name)
        if (value == null) errors += "$label has no $name"
        return value.orEmpty()
    }

    val category = text("category")
    val severity = text("severity")
    val detail = text("detail")
    val first = json.row("first_row")
    val last = if (json.has("last_row")) json.row("last_row") else first
    val rows = if (first != null && last != null && first >= 1 && last >= first) first..last else null
    if (rows == null) errors += "$label needs first_row and last_row as positive numbers in order"
    return SafetyClaim(
        path = text("path"),
        rows = rows,
        fileLines = json.jsonText("numbering") == "line",
        category =
            SafetyCategory.entries.find { it.id == category.lowercase() } ?: SafetyCategory.OTHER.also {
                if (category.isNotEmpty()) errors += "$label has the unknown category '${category.clipLine(40)}'"
            },
        severity =
            SafetySeverity.entries.find { it != SafetySeverity.UNRATED && it.name == severity.uppercase() }
                ?: SafetySeverity.UNRATED.also {
                    if (severity.isNotEmpty()) errors += "$label has the unknown severity '${severity.clipLine(40)}'"
                },
        title = text("title").ifEmpty { detail.clipLine(80) }.ifEmpty { "Untitled finding" },
        detail = detail,
        suggestion = json.jsonText("suggestion"),
    )
}

private fun JsonObject.row(name: String): Int? = jsonText(name)?.toDoubleOrNull()?.takeIf { it % 1.0 == 0.0 }?.toInt()

/** A checked claim: exactly one of [finding] and [problem] is set. */
internal class CheckedClaim(
    val finding: SafetyFinding? = null,
    val problem: SafetyProblem? = null,
)

/**
 * Places the claims of one turn in the reviewed files. A claim needs a reviewed file and rows of which at least one was
 * [given] to the model in that turn; any other becomes a problem, so that a possible finding is never lost silently.
 */
internal class SafetyCitations(
    private val scope: Map<String, SafetyEvidence>,
    private val given: GivenText,
    private val origin: String,
) {
    fun check(claim: SafetyClaim): CheckedClaim {
        val evidence =
            scope[claim.path] ?: scope[claim.path.removePrefix("./")]
                ?: return reject(claim, null, "it names a file that is not in this review: '${claim.path.clipLine(200)}'")
        val rows = claim.rows ?: return reject(claim, evidence, "it does not cite valid rows")
        val finding =
            when {
                // A patch has its own row numbers, so a file line must never be taken for a row.
                evidence.isPatch && claim.fileLines -> byFileLines(claim, evidence, rows)
                else -> byRows(claim, evidence, rows) ?: if (evidence.isPatch) byFileLines(claim, evidence, rows) else null
            }
        return finding?.let { CheckedClaim(finding = it) }
            ?: reject(claim, evidence, "it cites ${rows.label}, which the model was not given")
    }

    private fun byRows(
        claim: SafetyClaim,
        evidence: SafetyEvidence,
        rows: IntRange,
    ): SafetyFinding? {
        if (rows.last > evidence.rows.size) return null
        val sent = given.evidence(evidence).citation(rows) ?: return null
        val location = evidence.location(rows) ?: SafetyLocation(evidence.file.path, null)
        return finding(claim, location, evidence.excerpt(rows), evidence.touchesChange(rows), sent)
    }

    /** [lines] of the after side: the patch rows that show them when those were given, else the file as a tool showed it. */
    private fun byFileLines(
        claim: SafetyClaim,
        evidence: SafetyEvidence,
        lines: IntRange,
    ): SafetyFinding? {
        val path = evidence.file.path
        val shown =
            (1..evidence.rows.size).filter { row ->
                val location = evidence.location(row..row)
                location?.side == LineSide.AFTER && location.lines?.first?.let { it in lines } == true
            }
        if (shown.isNotEmpty()) byRows(claim, evidence, shown.first()..shown.last())?.let { return it }
        for ((document, coverage) in given.wholeFiles(path)) {
            if (lines.last > coverage.size) continue
            val sent = coverage.citation(lines) ?: continue
            val excerpt = sourceLines(document.text).subList(lines.first - 1, lines.last).joinToString("\n")
            val touches = shown.any { evidence.touchesChange(it..it) == true }
            return finding(claim, SafetyLocation(path, lines), excerpt, touches, sent)
        }
        return null
    }

    private fun finding(
        claim: SafetyClaim,
        location: SafetyLocation,
        excerpt: String,
        onChangedLine: Boolean?,
        sent: Boolean,
    ) = SafetyFinding(
        source = SafetySource.LLM,
        origin = origin,
        rule = claim.category.id,
        title = claim.title,
        detail = claim.detail,
        severity = claim.severity,
        location = location,
        excerpt = excerpt.take(MAX_EXCERPT_CHARS),
        suggestion = claim.suggestion,
        onChangedLine = onChangedLine,
        citedLinesSent = sent,
    )

    private fun reject(
        claim: SafetyClaim,
        evidence: SafetyEvidence?,
        reason: String,
    ): CheckedClaim {
        val detail = claim.detail.clipLine(300).let { if (it.isEmpty()) "" else " $it" }
        val message = "A finding was not accepted, because $reason. ${claim.title}:$detail"
        return CheckedClaim(problem = SafetyProblem(message, evidence?.file?.path))
    }

    private val IntRange.label: String get() = if (first == last) "row $first" else "rows $first-$last"

    private companion object {
        /** Enough to recognise the code; a cited row of a generated file can be megabytes long. */
        const val MAX_EXCERPT_CHARS = 4_000
    }
}
