package dev.insight.codereview

import com.google.gson.JsonParser
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.InplaceButton
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.llm.CompletionRequest
import dev.insight.llm.LlmRole
import dev.insight.model.CodeFile
import java.awt.Component
import java.awt.Container
import javax.swing.JLabel

/** Classification and summary runs of the Deep topics view against a fake model and an in-memory index. */
class DeepTopicsViewPlatformTest : BasePlatformTestCase() {
    private val saved = HashMap<String, DeepTopicFileEntries>()
    private val index =
        DeepTopicsIndexCore(load = { saved[it] }, save = { path, value ->
            if (value == null) saved.remove(path) else saved[path] = value
        })
    private var changes = 0

    private fun view(completion: suspend () -> CompletionFn?): DeepTopicsView =
        DeepTopicsView(
            project,
            completion = completion,
            tools = { emptyList() },
            onChanged = { changes++ },
            index = index,
            summaryContextChars = { 32_000 },
            summaryCache = null,
        ).also { Disposer.register(testRootDisposable, it) }

    /** A file that exists on disk, as classification saves topics only for sources that still do. */
    private fun source(): CodeFile {
        val text = "class Service {\n    void load() {\n        int x = 1;\n    }\n}\n"
        val disk =
            java.io.File
                .createTempFile("Service", ".java")
                .apply { deleteOnExit() }
        disk.writeText(text)
        return CodeFile("src/Service.java", disk.path, text)
    }

    private fun loaded(
        view: DeepTopicsView,
        file: CodeFile,
    ) {
        view.updateFiles(listOf(file), "Scope")
        waitFor { view.stats().isEmpty() && changes > 0 }
    }

    private fun waitFor(condition: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching("Deep topics", condition, 20)

    private fun descendants(component: Component): List<Component> =
        listOf(component) + (component as? Container)?.components.orEmpty().flatMap(::descendants)

    private fun labels(component: Component): List<String> = descendants(component).filterIsInstance<JLabel>().mapNotNull { it.text }

    private fun answer(request: CompletionRequest): Completion {
        val user = request.messages.last { it.role == LlmRole.USER }.content
        val nodes = runCatching { JsonParser.parseString(user).asJsonObject["nodes"].asJsonArray }.getOrNull()
        return if (nodes == null) {
            Completion("""{"topic":"Storage > Loading","reason":"Loads the data."}""")
        } else {
            val summaries =
                nodes.map { element ->
                    val node = element.asJsonObject
                    val segment = mutableMapOf<String, Any>("text" to "Summary.")
                    node["start_line"]?.let { segment["from"] = listOf(it.asString) }
                    node["children"]?.asJsonArray?.let { children ->
                        segment["from"] =
                            children.flatMap { it.asJsonObject["claims"].asJsonArray }.map { it.asJsonObject["cite"].asString }
                    }
                    mapOf("id" to node["id"].asInt, "segments" to listOf(segment))
                }
            Completion(
                com.google.gson
                    .Gson()
                    .toJson(mapOf("summaries" to summaries)),
            )
        }
    }

    fun testClassifyingLabelsEverySymbolAndSavesItForTheNextView() {
        val file = source()
        val view = view { { request -> answer(request) } }
        loaded(view, file)

        view.classifyOrStop()
        waitFor { !view.isRunning() }

        val stats = view.stats()
        assertEquals("1", stats[0].value)
        val (done, total) = stats[1].value.split(" / ")
        assertEquals(total, done)
        val entries = saved.getValue(file.absolutePath).entries
        assertEquals(setOf("Storage > Loading"), entries.map { it.topic }.toSet())
        assertEquals(setOf("Loads the data."), entries.map { it.reason }.toSet())

        view.summarizeOrStop()
        waitFor { !view.isSummarizing() }
        assertEquals(stats, view.stats())

        // A second view over the same index starts classified.
        changes = 0
        val reopened = view { null }
        reopened.updateFiles(listOf(file))
        waitFor { reopened.stats().isNotEmpty() }
        assertEquals(stats, reopened.stats())
    }

    fun testNoConfiguredModelIsReportedAndNothingIsClassified() {
        val view = view { null }
        loaded(view, source())

        view.classifyOrStop()
        waitFor { !view.isRunning() }

        assertTrue(view.stats().isEmpty())
        assertTrue(saved.isEmpty())
        val shown = labels(view.component)
        assertTrue(shown.toString(), shown.any { "No model is configured" in it })
    }

    fun testBrokenModelSetupIsReported() {
        val view = view { error("bad key") }
        loaded(view, source())

        view.classifyOrStop()
        waitFor { !view.isRunning() }

        val shown = labels(view.component)
        assertTrue(shown.toString(), shown.any { "The model could not be used: bad key" in it })
    }

    fun testStoppingARunKeepsSymbolsUnclassified() {
        val view = view { kotlinx.coroutines.awaitCancellation() }
        loaded(view, source())

        view.classifyOrStop()
        assertTrue(view.isRunning())
        view.classifyOrStop()

        assertFalse(view.isRunning())
        assertTrue(view.stats().isEmpty())
        val shown = labels(view.component)
        assertTrue(shown.toString(), shown.any { "Stopped. Classify again to continue." in it })
    }

    fun testErrorReplacesTheSymbols() {
        val view = view { null }
        loaded(view, source())

        view.setError("src/Service.java could not be found.")

        assertTrue(view.stats().isEmpty())
        assertEquals(listOf("src/Service.java could not be found."), labels(view.component))
    }

    fun testNoFilesShowsAnEmptyResult() {
        val view = view { null }

        view.updateFiles(emptyList())

        assertTrue(view.stats().isEmpty())
        assertEquals(1, changes)
        view.classifyOrStop()
        assertFalse(view.isRunning())
    }

    fun testClearingForgetsTheLabelsAndTheSavedTopics() {
        val file = source()
        val view = view { { request -> answer(request) } }
        loaded(view, file)
        view.classifyOrStop()
        waitFor { !view.isRunning() }

        descendants(view.component).filterIsInstance<InplaceButton>().single { it.toolTipText == "Clear deep topics" }.doClick()

        assertTrue(view.stats().isEmpty())
        waitFor { saved[file.absolutePath] == null }
    }

    fun testChangedFilesStopARunningClassification() {
        val file = source()
        val view = view { kotlinx.coroutines.awaitCancellation() }
        loaded(view, file)
        view.classifyOrStop()

        changes = 0
        view.updateFiles(listOf(CodeFile(file.path, file.absolutePath, "class Service {\n    void store() {}\n}\n")), "Scope")
        assertFalse(view.isRunning())
        waitFor { changes > 0 }

        val shown = labels(view.component)
        assertTrue(shown.toString(), shown.any { "Stopped because the files changed" in it })
    }
}
