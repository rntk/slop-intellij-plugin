package dev.insight.prompts

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.io.File

/**
 * What every pipeline registered in `plugin.xml` must satisfy. New pipelines are covered without changes here; a failure
 * names the pipeline and the part to fix.
 */
@Suppress("ktlint:standard:function-naming")
class PromptPipelineContractTest : BasePlatformTestCase() {
    // Unlike PromptCatalog.load(), this throws for broken contributors: duplicate ids, or unusable default texts.
    private val catalog by lazy { PromptCatalog.of(PromptContributor.EP_NAME.extensionList) }

    fun `test every contributor is usable`() {
        assertFalse(catalog.pipelines.isEmpty())
        assertEquals(catalog.pipelines.map { it.id }, PromptCatalog.load().pipelines.map { it.id })
    }

    fun `test every preview works with the defaults`() {
        for (pipeline in catalog.pipelines) {
            val blocks = pipeline.preview(Prompts.BUNDLED).blocks
            assertTrue("${pipeline.id} has an empty preview", blocks.isNotEmpty() && blocks.all { it.label.isNotBlank() })
            assertEquals("${pipeline.id} has a preview that varies", blocks, pipeline.preview(Prompts.BUNDLED).blocks)
            assertEquals(pipeline.id, "", Prompts.BUNDLED.fingerprint(pipeline))
        }
    }

    fun `test every part is used by the request of its pipelines`() {
        for (pipeline in catalog.pipelines) {
            for (part in pipeline.parts) {
                val marker = "MARKER-${part.id}"
                val text = marker + part.variables.filter { it.required }.joinToString("") { " {{${it.name}}}" }
                val prompts = Prompts(PromptCustomization.EMPTY.withText(part, text)) { id, problems -> fail("$id: $problems") }
                assertTrue(
                    "The preview of ${pipeline.id} does not use its part ${part.id}",
                    pipeline.preview(prompts).blocks.any { marker in it.text },
                )
                assertTrue("${pipeline.id} ignores ${part.id} in its fingerprint", prompts.fingerprint(pipeline).isNotEmpty())
            }
        }
    }

    fun `test every preview works with all optional tools disabled`() {
        for (pipeline in catalog.pipelines) {
            val customization =
                pipeline.tools.filter { !it.required }.fold(PromptCustomization.EMPTY) { edits, tool ->
                    edits.withToolEnabled(pipeline, tool, false)
                }
            val prompts = Prompts(customization)
            assertTrue(pipeline.id, pipeline.preview(prompts).blocks.isNotEmpty())
            assertEquals(
                pipeline.id,
                pipeline.tools.filter { it.required },
                pipeline.tools.filter { prompts.tools(pipeline).isEnabled(it.name) },
            )
            for (tool in pipeline.tools) assertTrue("${pipeline.id}/${tool.name}", tool.validate(tool.description).isEmpty())
        }
    }

    fun `test every prompt file belongs to a part`() {
        val root = File("src/main/resources/prompts")
        val files = root.walk().filter { it.extension == "md" }.map { it.relativeTo(root).invariantSeparatorsPath }
        val declared =
            catalog.pipelines
                .flatMap { it.parts }
                .map { it.resource }
                .toSet()
        // No request used chart/ when the pipelines were introduced. The other one is listed by summary pipelines with a read
        // tool, and none has one now.
        val dormant = setOf("review-summary-json-only.md")
        val unused = files.filter { it !in declared && it !in dormant && !it.startsWith("chart/") }.toList().sorted()
        assertEquals("Prompt files that users cannot see", emptyList<String>(), unused)
    }
}
