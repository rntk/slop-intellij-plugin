package dev.insight.decisions

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import dev.insight.prompts.PromptBlock
import dev.insight.prompts.PromptPreview

/** The preview of a Decisions pipeline: the body sent to the default backend, indented. */
internal fun DecisionRequest.toPromptPreview(): PromptPreview {
    val gson =
        GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .serializeNulls()
            .create()
    return PromptPreview(listOf(PromptBlock("Request JSON", gson.toJson(JsonParser.parseString(DecisionJson.encode(this))))))
}
