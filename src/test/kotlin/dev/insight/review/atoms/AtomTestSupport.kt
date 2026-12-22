package dev.insight.review.atoms

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.insight.decisions.DecisionRequest
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest

internal fun testAtom(
    name: String,
    first: Int,
    lines: Int = 5,
    path: String = "A.kt",
    trivial: Boolean = false,
) = ReviewAtom(
    id = "$path#$name",
    path = path,
    kind = AtomKind.DECLARATION,
    label = name,
    rows = first until first + lines,
    text = (0 until lines).joinToString("\n") { "$name line $it" },
    trivial = trivial,
)

/** One unit per atom of a source file. */
internal fun sourceUnits(
    path: String,
    text: String,
    declarations: List<AtomDeclaration>?,
): List<AtomUnit> = sourceAtoms(listOf(AtomSourceFile(path, text, declarations))).map { AtomUnit.of(listOf(it)) }

/** The units a code summary request asks about, by their batch key. */
internal fun requestedUnits(request: CompletionRequest): Map<String, JsonObject> =
    JsonParser
        .parseString(request.messages.last().content)
        .asJsonObject["units"]
        .asJsonObject
        .entrySet()
        .associate { it.key to it.value.asJsonObject }

/** Answers every unit with one sentence citing the first evidence row it was shown. */
internal fun citeFirstRow(request: CompletionRequest): Completion {
    val answers =
        requestedUnits(request).entries.joinToString(",") { (key, unit) ->
            val row =
                unit["parts"]
                    .asJsonArray[0]
                    .asJsonObject["evidence"]
                    .asString
                    .substringBefore('|')
                    .toInt()
            """"$key":[{"text":"Does unit $key","from":$row,"to":$row}]"""
        }
    return Completion("""{$answers}""")
}

/** The labels of the two sides of the merge pair asked about under [ref]. */
internal fun pairLabels(
    request: DecisionRequest,
    ref: String,
): Pair<String, String> {
    val item =
        request.state.asJsonObject["pairs"]
            .asJsonArray
            .map { it.asJsonObject }
            .single { it["ref"].asString == ref }
    return item["first"].asJsonObject["label"].asString to item["second"].asJsonObject["label"].asString
}
