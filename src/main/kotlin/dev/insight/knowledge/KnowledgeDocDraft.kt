package dev.insight.knowledge

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** One paragraph of a rendered doc and the selected claims it cites. */
internal data class DocParagraph(
    val text: String,
    val claimIds: List<String>,
)

/** The model's wording of a doc: cited [paragraphs], short entry-point [descriptions] by path, and what was dropped. */
internal data class DocDraft(
    val paragraphs: List<DocParagraph>,
    val descriptions: Map<String, String>,
    val warnings: List<String>,
)

private val COMMENT = Regex("<!--\\s*(.*?)\\s*-->", RegexOption.DOT_MATCHES_ALL)
private val WHITESPACE = Regex("\\s+")
private val BLANK_LINE = Regex("\\n\\s*\\n")
private val ID_SEPARATOR = Regex("[\\s,;]+")
private val NON_PROSE_PREFIXES = listOf("#", "- ", "* ", "Entry points")

/** The longest entry-point description kept from the model. */
internal const val MAX_ENTRY_DESCRIPTION = 80

/** Collapses runs of whitespace to single spaces and trims. */
internal fun collapseSpaces(text: String): String = text.trim().replace(WHITESPACE, " ")

/** [text] with collapsed whitespace, ending in sentence punctuation. */
internal fun sentence(text: String): String {
    val trimmed = collapseSpaces(text)
    return if (trimmed.isEmpty() || trimmed.last() in ".!?") trimmed else "$trimmed."
}

/** The claim ids listed in `<!-- ... -->` comments of [text]. */
internal fun commentIds(text: String): List<String> =
    COMMENT
        .findAll(text)
        .flatMap { it.groupValues[1].split(ID_SEPARATOR) }
        .filter { it.isNotBlank() }
        .toList()

internal fun stripComments(text: String): String = COMMENT.replace(text, " ")

/**
 * Reads a model reply as a [DocDraft]. JSON replies give paragraphs with `claimIds` and entry-point descriptions; any other
 * reply is split into prose paragraphs whose citations come from comments. Only ids in [known] are cited and only descriptions
 * of [entryPaths] are kept; paragraphs left without a valid citation are dropped with a warning.
 */
internal fun parseDocDraft(
    content: String,
    known: Set<String>,
    entryPaths: Set<String>,
): DocDraft {
    val warnings = mutableListOf<String>()
    val json = draftJson(content)
    val raw: List<Pair<String, List<String>>>
    val descriptions: Map<String, String>
    if (json != null) {
        raw = jsonParagraphs(json)
        descriptions = jsonDescriptions(json, entryPaths)
    } else {
        warnings += "Model reply was not JSON; read paragraphs and citation comments from the text"
        raw = proseParagraphs(content)
        descriptions = emptyMap()
    }
    val paragraphs = raw.mapNotNull { (text, ids) -> citedParagraph(text, ids, known, warnings) }
    return DocDraft(paragraphs, descriptions, warnings)
}

private fun citedParagraph(
    text: String,
    ids: List<String>,
    known: Set<String>,
    warnings: MutableList<String>,
): DocParagraph? {
    val (valid, unknown) = ids.distinct().partition { it in known }
    unknown.forEach { warnings += "Dropped citation of unknown claim id '$it'" }
    val clean = collapseSpaces(stripComments(text))
    if (clean.isEmpty()) return null
    if (valid.isEmpty()) {
        warnings += "Dropped a paragraph without valid citations"
        return null
    }
    return DocParagraph(sentence(clean), valid)
}

/** The JSON object in [content] when it has a `paragraphs` array; null for anything else. */
private fun draftJson(content: String): JsonObject? {
    val start = content.indexOf('{')
    val end = content.lastIndexOf('}')
    if (start < 0 || end <= start) return null
    val parsed = runCatching { JsonParser.parseString(content.substring(start, end + 1)) }.getOrNull()
    return (parsed as? JsonObject)?.takeIf { it.get("paragraphs") is JsonArray }
}

private fun JsonObject.string(name: String): String? = get(name)?.takeIf(JsonElement::isJsonPrimitive)?.asString

private fun JsonObject.objects(name: String): List<JsonObject> = (get(name) as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()

private fun jsonParagraphs(json: JsonObject): List<Pair<String, List<String>>> =
    json.objects("paragraphs").map { obj ->
        val text = obj.string("text").orEmpty()
        val ids = (obj.get("claimIds") as? JsonArray)?.mapNotNull { it.takeIf(JsonElement::isJsonPrimitive)?.asString }.orEmpty()
        text to ids + commentIds(text)
    }

private fun jsonDescriptions(
    json: JsonObject,
    entryPaths: Set<String>,
): Map<String, String> {
    val descriptions = LinkedHashMap<String, String>()
    for (obj in json.objects("entryPoints")) {
        val path = obj.string("path")?.trim()?.trim('/') ?: continue
        val desc =
            obj
                .string("description")
                ?.let(::stripComments)
                ?.trim()
                .orEmpty()
        if (path in entryPaths && desc.isNotEmpty() && desc.length <= MAX_ENTRY_DESCRIPTION) descriptions[path] = desc.trimEnd('.')
    }
    return descriptions
}

private fun proseParagraphs(content: String): List<Pair<String, List<String>>> =
    content
        .split(BLANK_LINE)
        .map { it.trim() }
        .filter { block -> block.isNotEmpty() && NON_PROSE_PREFIXES.none { block.startsWith(it) } }
        .map { it to commentIds(it) }
