package dev.insight.review

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.insight.llm.JsonSchemas
import dev.insight.llm.clipLine

/** The answer shape of every summary request, for the instructions; [ReviewSummaryCodec.schema] enforces it where supported. */
internal const val SUMMARY_JSON_SHAPE = """{"summaries":[{"id":1,"segments":[{"text":"…","from":["…"]}]}]}"""

/** JSON request and response format shared by code and diff summary generation. */
internal object ReviewSummaryCodec {
    fun encode(nodes: List<JsonObject>): String =
        JsonObject()
            .apply {
                add("required_output_ids", JsonArray().apply { nodes.indices.forEach { add(it + 1) } })
                add("nodes", JsonArray().apply { nodes.forEach { add(it) } })
            }.toString()

    /** What one node's "from" entries may refer to. */
    internal sealed interface Citations {
        /** Evidence lines numbered [rows]; empty when the leaf has nothing to cite. */
        data class Lines(
            val rows: IntRange,
            val changedRows: Set<Int>? = null,
        ) : Citations

        /** The claim segments of each child, by position. */
        data class Children(
            val claims: List<List<Int>>,
        ) : Citations

        val citable: Boolean get() =
            when (this) {
                is Lines -> !rows.isEmpty()
                is Children -> claims.any { it.isNotEmpty() }
            }

        /** The sources one "from" entry names; nothing for an entry outside the evidence or the children's claims. */
        fun parse(entry: String): List<SummarySource> {
            val value =
                entry
                    .trim()
                    .removePrefix("[")
                    .removeSuffix("]")
                    .trim()
            return when (this) {
                is Lines -> {
                    val match = LINES.matchEntire(value) ?: return emptyList()
                    val first = match.groupValues[1].toIntOrNull() ?: return emptyList()
                    val last = if (match.groupValues[2].isEmpty()) first else match.groupValues[2].toIntOrNull() ?: return emptyList()
                    if (first in rows && last in rows && first <= last) listOf(SummarySource.Rows(first, last)) else emptyList()
                }
                is Children -> {
                    val match = CLAIM.matchEntire(value) ?: return emptyList()
                    val child = (match.groupValues[1].toIntOrNull() ?: return emptyList()) - 1
                    val claims = claims.getOrNull(child) ?: return emptyList()
                    val segment =
                        if (match.groupValues[2].isEmpty()) {
                            null
                        } else {
                            (match.groupValues[2].toIntOrNull() ?: return emptyList()) - 1
                        }
                    if (segment == null) {
                        claims.map { SummarySource.Claim(child, it) }
                    } else if (segment in claims) {
                        listOf(SummarySource.Claim(child, segment))
                    } else {
                        emptyList()
                    }
                }
            }
        }

        private companion object {
            val LINES = Regex("""(\d+)(?:\s*[-–]\s*(\d+))?""")
            val CLAIM = Regex("""C?(\d+)(?:\.S?(\d+))?""")
        }
    }

    private val SCHEMA =
        JsonSchemas.obj(
            "summaries" to
                JsonSchemas.array(
                    JsonSchemas.obj(
                        "id" to JsonSchemas.integer(),
                        "segments" to
                            JsonSchemas.array(
                                JsonSchemas.obj(
                                    "text" to JsonSchemas.string(),
                                    "from" to JsonSchemas.array(JsonSchemas.string()),
                                ),
                            ),
                    ),
                ),
        )

    fun schema(count: Int): JsonObject =
        SCHEMA.deepCopy().apply {
            val summaries = getAsJsonObject("properties").getAsJsonObject("summaries")
            summaries.addProperty("minItems", count)
            summaries.addProperty("maxItems", count)
            summaries
                .getAsJsonObject("items")
                .getAsJsonObject("properties")
                .getAsJsonObject("id")
                .add("enum", JsonArray().apply { (1..count).forEach { add(it) } })
        }

    /** Accepted summaries and, for rejected answers, what was wrong; both by 1-based position. */
    data class Decoded(
        val summaries: Map<Int, Summary>,
        val problems: Map<Int, String>,
    )

    /**
     * Summaries by 1-based position. Unexpected output ids reject the batch; duplicate ids, invalid citations and
     * uncited claims reject the affected nodes. Only punctuation and connectors may go uncited.
     */
    fun decode(
        answer: JsonObject,
        citations: List<Citations>,
    ): Decoded {
        val entries =
            answer.get("summaries")?.takeIf { it.isJsonArray }?.asJsonArray
                ?: return Decoded(
                    emptyMap(),
                    citations.indices.associate {
                        (it + 1) to
                            "Missing summaries array; return the complete envelope: $SUMMARY_JSON_SHAPE."
                    },
                )
        val unexpected =
            entries.any { element ->
                val id = element.takeIf { it.isJsonObject }?.asJsonObject?.get("id")
                val number = id?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble
                number == null || number % 1.0 != 0.0 || number < 1 || number > citations.size
            }
        if (unexpected) {
            return Decoded(
                emptyMap(),
                citations.indices.associate {
                    (it + 1) to
                        "Unexpected output id. Return only required_output_ids ${(1..citations.size).toList()}; children are evidence, not output nodes."
                },
            )
        }
        val result = HashMap<Int, Summary>()
        val problems = HashMap<Int, String>()
        val duplicates = hashSetOf<Int>()
        for (element in entries) {
            val entry = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val id =
                entry
                    .get("id")
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                    ?.asDouble
                    ?.takeIf { it % 1.0 == 0.0 && it >= 1 && it <= citations.size }
                    ?.toInt() ?: continue
            val allowed = citations[id - 1]
            val uncited = mutableListOf<String>()
            val segments =
                entry.get("segments")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { item ->
                    val segment = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                    val text = segment.get("text")?.takeIf { it.isJsonPrimitive }?.asString ?: return@mapNotNull null
                    val from =
                        segment
                            .get("from")
                            ?.takeIf { it.isJsonArray }
                            ?.asJsonArray
                            ?.mapNotNull { it.takeIf { it.isJsonPrimitive }?.asString }
                            .orEmpty()
                    val invalid = from.filter { allowed.parse(it).isEmpty() }
                    if (invalid.isNotEmpty()) {
                        uncited += "Invalid citations: " + invalid.joinToString() +
                            ". Use only supplied source labels or ascending line ranges entirely within this page."
                    }
                    val sources = from.flatMap(allowed::parse).distinct()
                    if (allowed is Citations.Lines &&
                        !allowed.changedRows.isNullOrEmpty() &&
                        sources.isNotEmpty() &&
                        !connector(text) &&
                        sources.none { source ->
                            source is SummarySource.Rows && allowed.changedRows.any { it in source.first..source.last }
                        }
                    ) {
                        uncited +=
                            "\"${text.trim().clipLine(
                                80,
                            )}\" cites only unchanged context; cite an added or removed patch row establishing the change"
                    }
                    if (allowed.citable && sources.isEmpty() && !connector(text)) {
                        uncited +=
                            if (from.isEmpty()) {
                                "\"${text.trim().clipLine(80)}\" cites nothing"
                            } else {
                                "\"${text.trim().clipLine(80)}\" cites ${from.joinToString()}, " +
                                    "which ${if (allowed is Citations.Lines) "are not lines of this node's evidence" else "are not claims of this node's children"}"
                            }
                    }
                    SummarySegment(text, sources)
                } ?: continue
            val summary = Summary.of(segments) ?: continue
            if (uncited.isEmpty() &&
                allowed.citable &&
                summary.segments.all { it.sources.isEmpty() }
            ) {
                uncited += "no segment cites anything"
            }
            if (uncited.isNotEmpty()) {
                problems[id] =
                    "Every claim must cite this node's own ${if (allowed is Citations.Lines) "evidence lines" else "child claims"}, " +
                    "but ${uncited.joinToString("; ")}."
                continue
            }
            if (result.put(id, summary) != null) duplicates += id
        }
        // Two answers for one node cannot both describe it; neither is trusted.
        duplicates.forEach {
            result.remove(it)
            problems[it] = "The node was answered more than once; answer it exactly once."
        }
        return Decoded(result, problems)
    }

    /** Punctuation alone, or a few connecting words such as " and " or ", while " that end no sentence. */
    fun connector(text: String): Boolean {
        val words = WORD.findAll(text).map { it.value.lowercase() }.toList()
        if (words.isEmpty()) return true
        return words.size <= 3 && words.all { it in CONNECTOR_WORDS } && text.trimEnd().lastOrNull()?.let { it in ".!?" } != true
    }

    private val WORD = Regex("""[\p{L}\p{N}]+""")
    private val CONNECTOR_WORDS =
        setOf(
            "a",
            "an",
            "the",
            "and",
            "or",
            "but",
            "nor",
            "of",
            "to",
            "in",
            "on",
            "at",
            "by",
            "for",
            "with",
            "from",
            "into",
            "onto",
            "as",
            "is",
            "are",
            "was",
            "were",
            "be",
            "been",
            "it",
            "its",
            "this",
            "that",
            "these",
            "those",
            "so",
            "than",
            "then",
            "via",
            "per",
            "also",
            "both",
            "each",
            "all",
            "any",
            "which",
            "who",
            "what",
            "when",
            "where",
            "while",
            "yet",
            "not",
        )
}
