package dev.insight.review.safety.scanner

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import dev.insight.review.safety.SafetySeverity
import java.io.ByteArrayOutputStream

/** One result of a report, before it is matched to a reviewed file. */
data class ReportedIssue(
    val rule: String,
    val title: String,
    val detail: String,
    val severity: SafetySeverity,
    /** A decoded file path with `/` separators, absolute or relative to the scan root; null when the tool named no file. */
    val path: String?,
    val lines: IntRange?,
    val suggestion: String? = null,
)

/** What a report says. [problems] are what the tool itself could not check. */
data class ScannerReport(
    val issues: List<ReportedIssue>,
    val problems: List<String> = emptyList(),
    /** Results the tool marked as suppressed; they are not in [issues]. */
    val suppressed: Int = 0,
    /** The report says the run did not succeed. */
    val failed: Boolean = false,
)

/** The text is not a report of the expected format, so it says nothing about findings. */
class ReportFormatException(
    message: String,
) : Exception(message)

/**
 * Reads SARIF 2.1.0. Unknown and missing optional fields are tolerated; a document without runs, or whose results are not a
 * list, is not. Single runs and results that cannot be read are counted in the problems, so they never pass for a clean scan.
 */
fun parseSarif(text: String): ScannerReport {
    val root =
        try {
            JsonParser.parseString(text.removePrefix("\uFEFF")).asObject()
        } catch (e: JsonParseException) {
            throw ReportFormatException("The report is not valid JSON: ${e.message?.take(MAX_TITLE)}")
        } ?: throw ReportFormatException("The report is not a SARIF document")
    val runs = root.objects("runs")
    if (runs.isEmpty()) throw ReportFormatException("The report has no SARIF runs")
    val issues = mutableListOf<ReportedIssue>()
    val problems = mutableListOf<String>()
    var suppressed = 0
    var failed = false
    unreadable(root, "runs")?.let(problems::add)
    for (json in runs) {
        val results = json.get("results")
        if (results != null && !results.isJsonNull && !results.isJsonArray) {
            throw ReportFormatException("The results of a SARIF run are not a list")
        }
        unreadable(json, "results")?.let(problems::add)
        val run = SarifRun(json)
        for (invocation in json.objects("invocations")) {
            if (invocation.primitive("executionSuccessful")?.asString == "false") failed = true
            val notifications =
                invocation.objects("toolExecutionNotifications") + invocation.objects("toolConfigurationNotifications")
            for (notification in notifications) {
                if ((notification.string("level") ?: "warning") !in PROBLEM_LEVELS) continue
                val message =
                    notification
                        .obj("message")
                        ?.string("text") ?: notification.obj("descriptor")?.string("id")
                if (message == null) continue
                val path = notification.objects("locations").firstNotNullOfOrNull { run.path(it) }
                problems += if (path == null) message else "$path: $message"
            }
        }
        for (result in json.objects("results")) {
            // "pass", "notApplicable" and the like are not findings.
            if (result.string("kind").let { it != null && it !in FINDING_KINDS }) continue
            if (result.string("baselineState") == "absent") continue
            if (result.objects("suppressions").any { it.string("status") !in NOT_SUPPRESSING }) {
                suppressed++
                continue
            }
            issues += run.issue(result)
        }
    }
    return ScannerReport(issues, problems.distinct(), suppressed, failed)
}

/** Says how many entries of the list [name] are not objects; null when all are. */
private fun unreadable(
    json: JsonObject,
    name: String,
): String? {
    val count = (json.get(name) as? JsonArray)?.count { !it.isJsonObject } ?: 0
    return if (count == 0) null else "The report has malformed entries in \"$name\" that could not be read: $count"
}

private class SarifRun(
    private val run: JsonObject,
) {
    private val driver = run.obj("tool")?.obj("driver")
    private val rules = driver?.objects("rules").orEmpty()
    private val rulesById =
        (
            rules +
                run
                    .obj("tool")
                    ?.objects("extensions")
                    .orEmpty()
                    .flatMap { it.objects("rules") }
        ).associateBy { it.string("id") }
    private val bases = run.obj("originalUriBaseIds")
    private val artifacts = run.objects("artifacts")

    fun issue(result: JsonObject): ReportedIssue {
        val reference = result.obj("rule")
        val index = result.int("ruleIndex") ?: reference?.int("index")
        val named = result.string("ruleId") ?: reference?.string("id")
        val rule = rulesById[named] ?: index?.let(rules::getOrNull)
        val id = named ?: rule?.string("id") ?: ""
        val message = message(result, rule)
        // Some tools only repeat the rule id in the short description, and the message then says more.
        val short =
            rule
                ?.obj("shortDescription")
                ?.string("text")
                ?.takeIf { it.isNotBlank() && (id.isEmpty() || id !in it) }
        val title = (short ?: message.lineSequence().firstOrNull { it.isNotBlank() } ?: id).trim().take(MAX_TITLE)
        val help = rule?.string("helpUri")
        val location = result.objects("locations").firstOrNull()
        val region = location?.obj("physicalLocation")?.obj("region")
        return ReportedIssue(
            rule = id,
            title = title.ifEmpty { "Finding" },
            detail = listOfNotNull(message.trim().ifEmpty { title }, help).joinToString("\n\n"),
            severity = severity(result, rule),
            path = location?.let(::path),
            lines = region?.let(::lineRange),
            suggestion = result.objects("fixes").firstNotNullOfOrNull { it.obj("description")?.string("text") },
        )
    }

    private fun lineRange(region: JsonObject): IntRange? {
        val start = region.int("startLine")?.takeIf { it > 0 } ?: return null
        val end = if (region.has("endLine")) region.int("endLine") ?: return null else start
        if (end < start) return null
        // An end at column 1 stops before that line.
        val last = if (end > start && region.int("endColumn") == 1) end - 1 else end
        return start..last
    }

    private fun message(
        result: JsonObject,
        rule: JsonObject?,
    ): String {
        val message = result.obj("message")
        val template =
            message?.string("text")
                ?: message?.string("id")?.let { rule?.obj("messageStrings")?.obj(it)?.string("text") }
                ?: rule?.obj("fullDescription")?.string("text")
                ?: ""
        val arguments = (message?.get("arguments") as? JsonArray)?.map { it.asText().orEmpty() }.orEmpty()
        return arguments.foldIndexed(template) { i, text, argument -> text.replace("{$i}", argument) }
    }

    private fun severity(
        result: JsonObject,
        rule: JsonObject?,
    ): SafetySeverity {
        val score =
            listOf(result, rule).firstNotNullOfOrNull {
                it
                    ?.obj("properties")
                    ?.primitive("security-severity")
                    ?.asString
                    ?.toDoubleOrNull()
            }
        if (score != null && score > 0) {
            return when {
                score >= 9 -> SafetySeverity.CRITICAL
                score >= 7 -> SafetySeverity.HIGH
                score >= 4 -> SafetySeverity.MEDIUM
                else -> SafetySeverity.LOW
            }
        }
        return when (result.string("level") ?: rule?.obj("defaultConfiguration")?.string("level")) {
            "error" -> SafetySeverity.HIGH
            "warning" -> SafetySeverity.MEDIUM
            "note" -> SafetySeverity.LOW
            "none" -> SafetySeverity.INFO
            else -> SafetySeverity.UNRATED
        }
    }

    fun path(location: JsonObject): String? {
        var artifact = location.obj("physicalLocation")?.obj("artifactLocation") ?: return null
        if (artifact.string("uri") == null) {
            artifact = artifact.int("index")?.let(artifacts::getOrNull)?.obj("location") ?: return null
        }
        val uri = artifact.string("uri") ?: return null
        return resolve(uri, artifact.string("uriBaseId"), depth = 0).takeIf { it.isNotEmpty() }
    }

    /** A base that the report does not define, such as `%SRCROOT%`, means the scan root. */
    private fun resolve(
        uri: String,
        baseId: String?,
        depth: Int,
    ): String {
        val path = uriPath(uri)
        if (isAbsolutePath(path) || baseId == null || depth > MAX_BASES) return path
        val base = bases?.obj(baseId) ?: return path
        val parent = resolve(base.string("uri").orEmpty(), base.string("uriBaseId"), depth + 1)
        return if (parent.isEmpty()) path else parent.trimEnd('/') + "/" + path
    }
}

/** A `file:` URI or a relative reference as a decoded path with `/` separators. */
internal fun uriPath(uri: String): String {
    var path = uri
    if (path.startsWith("file:", ignoreCase = true)) {
        path = path.substring("file:".length)
        if (path.startsWith("//")) {
            val slash = path.indexOf('/', 2)
            path = if (slash < 0) "" else path.substring(slash)
        }
        if (DRIVE_AFTER_SLASH.containsMatchIn(path)) path = path.substring(1)
    }
    return percentDecode(path).replace('\\', '/').removePrefix("./")
}

/** Unlike `URLDecoder`, keeps `+` and leaves a `%` that starts no escape. */
private fun percentDecode(text: String): String {
    if ('%' !in text) return text
    val result = StringBuilder()
    val bytes = ByteArrayOutputStream()
    var i = 0
    while (i < text.length) {
        val byte = if (text[i] == '%' && i + 2 < text.length) text.substring(i + 1, i + 3).toIntOrNull(16) else null
        if (byte != null && byte >= 0) {
            bytes.write(byte)
            i += 3
            continue
        }
        if (bytes.size() > 0) {
            result.append(bytes.toByteArray().decodeToString())
            bytes.reset()
        }
        result.append(text[i++])
    }
    return result.append(bytes.toByteArray().decodeToString()).toString()
}

internal fun isAbsolutePath(path: String): Boolean = path.startsWith('/') || path.startsWith('\\') || DRIVE.containsMatchIn(path)

/**
 * Reads `path:line[:column]: message` lines and ignores other lines. Blank output means no findings; other output without
 * a single matching line is not a report.
 */
fun parseLines(text: String): ScannerReport {
    val issues =
        text
            .lineSequence()
            .mapNotNull { LINE.matchEntire(it.trimEnd()) }
            .mapNotNull { match ->
                val (path, line, message) = match.destructured
                val number = line.toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
                ReportedIssue(
                    rule = "",
                    title = message.trim().take(MAX_TITLE).ifEmpty { "Finding" },
                    detail = message.trim(),
                    severity = SafetySeverity.UNRATED,
                    path = path.replace('\\', '/').removePrefix("./"),
                    lines = number..number,
                )
            }.toList()
    if (issues.isEmpty() && text.isNotBlank()) {
        throw ReportFormatException("No line of the output has the form path:line[:column]: message")
    }
    return ScannerReport(issues)
}

private fun JsonElement?.asObject(): JsonObject? = this as? JsonObject

private fun JsonElement?.asText(): String? = if (this != null && isJsonPrimitive) asString else null

private fun JsonObject.obj(name: String): JsonObject? = get(name).asObject()

private fun JsonObject.objects(name: String): List<JsonObject> {
    val array = get(name) as? JsonArray ?: return emptyList()
    return array.mapNotNull { it.asObject() }
}

private fun JsonObject.primitive(name: String) = get(name)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive

private fun JsonObject.string(name: String): String? = primitive(name)?.asString

private fun JsonObject.int(name: String): Int? = string(name)?.toIntOrNull()?.takeIf { it >= 0 }

private const val MAX_TITLE = 160
private const val MAX_BASES = 8
private val PROBLEM_LEVELS = setOf("error", "warning")
private val FINDING_KINDS = setOf("fail", "open", "review")
private val NOT_SUPPRESSING = setOf("rejected", "underReview")
private val DRIVE = Regex("^[A-Za-z]:")
private val DRIVE_AFTER_SLASH = Regex("^/[A-Za-z]:")
private val LINE = Regex("""^\s*((?:[A-Za-z]:)?[^:]+):(\d+)(?::\d+)?:\s*(.*)$""")
