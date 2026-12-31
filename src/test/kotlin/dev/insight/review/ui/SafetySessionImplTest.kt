package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import dev.insight.codereview.CodeReviewState
import dev.insight.codereview.codeFile
import dev.insight.codereview.codeSnapshot
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionLimits
import dev.insight.decisions.DecisionRequest
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.llm.LlmApiException
import dev.insight.llm.LlmRole
import dev.insight.model.ChunkOptions
import dev.insight.model.CodeFile
import dev.insight.prompts.Prompts
import dev.insight.review.CONFIRM_REQUESTS
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewDiskCache
import dev.insight.review.safety.SafetyFinding
import dev.insight.review.safety.SafetyResultCache
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.SafetyTriageStore
import dev.insight.review.safety.llm.SafetyScanLimits
import dev.insight.review.safety.scanner.ProcessOutcome
import dev.insight.review.safety.scanner.ScannerConfig
import dev.insight.review.safety.scanner.ScannerOutput
import dev.insight.review.safety.scanner.ScannerRunner
import dev.insight.review.safety.scanner.ScannerSettings
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

class SafetySessionImplTest {
    @get:Rule val folder = TemporaryFolder()

    private val state = CodeReviewState()
    private val diskDirectory: Path by lazy { folder.newFolder("cache").toPath() }
    private val scannerSettings = ScannerSettings()
    private val memory =
        object : SafetyFocusMemory {
            override var focus = ""
        }

    /** Paths of the files in each request, and requests that wait until they are let go. */
    private val scanned = Collections.synchronizedList(mutableListOf<String>())
    private val asked = Collections.synchronizedList(mutableListOf<String>())
    private val held = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val opened = mutableListOf<SafetyFinding>()
    private val confirmations = mutableListOf<Int>()
    private var model = "one"

    /** The model each client was created for, and what happens while a large run is confirmed. */
    private val clients = mutableListOf<String>()
    private var whileConfirming: () -> Unit = {}
    private var decisionsServer = "local"
    private var decisionsProblem: String? = null
    private var completionFailure: Exception? = null
    private var decisionFailure: Exception? = null

    /** A finding every answer has besides its own. */
    private var strayFinding: String? = null
    private var scoreOf: (String) -> Double = { 0.9 }

    /** The work under the IDE's progress, cancelled there. */
    private var cancelInIde: () -> Unit = {}

    private val project =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Project::class.java)) { _, method, _ ->
            error("Unexpected ${method.name}")
        } as Project

    private fun path(text: String) = checkNotNull(Regex("[a-z]\\.kt").find(text)).value

    private suspend fun complete(request: CompletionRequest): Completion {
        val path = path(request.messages.last { it.role == LlmRole.USER }.content)
        scanned += path
        completionFailure?.let { throw it }
        held[path]?.await()
        val finding =
            """{"path":"$path","first_row":1,"last_row":1,"category":"secrets","severity":"high","title":"Key in $path","detail":"A key."}"""
        return Completion("""{"findings":[${listOfNotNull(finding, strayFinding).joinToString(",")}]}""")
    }

    private suspend fun decide(request: DecisionRequest): DecisionResponse {
        val path = path(request.state.toString())
        asked += path
        held["check $path"]?.await()
        decisionFailure?.let { throw it }
        return DecisionResponse("fake", request.questions.mapValues { DecisionAnswer.Noul(scoreOf(path)) }, DecisionUsage(1, 1))
    }

    private fun ports(
        limits: SafetyScanLimits,
        confirm: Boolean,
    ) = SafetyPorts(
        mode =
            object : SafetyMode {
                override fun reviewName() = "Review"

                override fun tools() = emptyList<dev.insight.agent.ChatTool>()

                override suspend fun confirmLargeRun(
                    requests: Int,
                    what: String,
                ): Boolean {
                    confirmations += requests
                    whileConfirming()
                    return confirm
                }

                override fun open(finding: SafetyFinding) {
                    opened += finding
                }
            },
        model = {
            val name = model
            SafetyModel(name, name) {
                clients += name
                ::complete
            }
        },
        scanLimits = { limits },
        prompts = { Prompts.BUNDLED },
        decisions = { if (decisionsProblem == null) ::decide else null },
        decisionLimits = { DecisionLimits(64_000, 32_000) },
        decisionsIdentity = { decisionsServer },
        decisionsProblem = { decisionsProblem },
        scannerRunner =
            ScannerRunner(
                { spec ->
                    val name = spec.command.first().substringAfterLast('/')
                    held[name]?.await()
                    if (name == "broken") ProcessOutcome(3) else ProcessOutcome(1, "a.kt:1: $name in a\nb.kt:1: $name in b\n")
                },
                { true },
                { Path.of("/bin/$it") },
                folder.root.toPath(),
            ),
        programFound = { it == "one" },
        projectDirectory = null,
        scannerSettings = scannerSettings,
        triage = SafetyTriageStore(),
        cache = SafetyResultCache(ReviewDiskCache(diskDirectory)),
        focusMemory = memory,
        withProgress = { _, work ->
            coroutineScope {
                cancelInIde = { cancel() }
                work()
            }
        },
    )

    private fun test(
        limits: SafetyScanLimits = SafetyScanLimits(batchUnits = 1),
        confirm: Boolean = true,
        block: suspend CoroutineScope.(SafetySessionImpl) -> Unit,
    ) = runBlockingWithTimeout {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            block(SafetySessionImpl(project, scope, state, false, ports(limits, confirm), updateMillis = 1, setupCheckMillis = 5))
        } finally {
            scope.cancel()
        }
    }

    private suspend fun until(condition: () -> Boolean) {
        while (!condition()) delay(2)
    }

    private suspend fun SafetySession.finish(source: SafetySource) = until { !progress(source).running }

    private fun review(vararg files: CodeFile) = state.update(codeSnapshot(*files))

    private fun file(
        path: String,
        text: String = "val key = \"$path\"\n",
    ) = codeFile(path, text)

    private fun hold(name: String) = CompletableDeferred<Unit>().also { held[name] = it }

    private fun SafetySession.paths(source: SafetySource) =
        findings.filter { it.finding.source == source }.map { it.finding.location.path }.sorted()

    /** The files [source] read completely. */
    private fun SafetySession.covered(source: SafetySource): List<String> {
        val coverage = runs[source]?.coverage.orEmpty()
        return coverage.filter { it.complete }.map { it.path }
    }

    /** The files [source] says were not read, by rows or by a problem. */
    private fun SafetySession.unchecked(source: SafetySource): List<String> {
        val run = checkNotNull(runs[source])
        return (run.coverage.filter { !it.complete }.map { it.path } + run.problems.mapNotNull { it.path }).distinct().sorted()
    }

    private fun scanners(vararg names: String) =
        scannerSettings.update(
            names.map {
                ScannerConfig(it, it, enabled = true, executable = it, output = ScannerOutput.LINES, findingExitCodes = setOf(1))
            },
        )

    private val llm = SafetySource.LLM
    private val check = SafetySource.CHECK
    private val scanner = SafetySource.SCANNER

    @Test fun `a stopped scan keeps the files that are done and lists the others as not checked`() {
        review(file("a.kt"), file("b.kt"), file("c.kt"))
        for (stop in listOf<(SafetySession) -> Unit>({ it.stop(llm) }, { cancelInIde() })) {
            hold("b.kt")
            hold("c.kt")
            test { session ->
                assertTrue(session.stats().isEmpty())
                session.runScan("")
                assertTrue(session.progress(llm).running)
                session.runScan("a second run is ignored")
                until { "b.kt" in scanned && session.findings.isNotEmpty() }
                assertEquals(3, session.progress(llm).total)
                stop(session)
                session.finish(llm)

                assertEquals(listOf("a.kt"), session.paths(llm))
                assertEquals(listOf("a.kt"), session.covered(llm))
                assertEquals(listOf("b.kt", "c.kt"), session.unchecked(llm))
                assertTrue(session.runs.getValue(llm).cancelled)
                assertEquals(SAFETY_STOPPED, session.progress(llm).failure)
                assertEquals(
                    listOf(ReviewTileStat("1", "open finding"), ReviewTileStat("2", "files not fully checked")),
                    session.stats(),
                )
            }
            scanned.clear()
        }
    }

    @Test fun `stopped checks keep their scores and the other files are not checked`() {
        review(file("a.kt"), file("b.kt"))
        hold("check b.kt")
        test { session ->
            session.runChecks(listOf("Is there a key?"))
            until { session.findings.isNotEmpty() }
            // A file has no coverage until the run ends, so nothing looks checked too early.
            assertEquals(listOf("a.kt", "b.kt"), session.unchecked(check))
            cancelInIde()
            session.finish(check)
            assertEquals(listOf("a.kt"), session.paths(check))
            assertEquals(listOf("a.kt"), session.covered(check))
            assertEquals(listOf("b.kt"), session.unchecked(check))
            assertTrue(session.runs.getValue(check).cancelled)
        }
    }

    @Test fun `a stopped scanner run keeps the scanners that finished`() {
        review(file("a.kt"), file("b.kt"))
        scanners("one", "two")
        hold("two")
        test { session ->
            session.runScanners()
            until { "one" in session.scannerResults }
            session.stop(scanner)
            session.finish(scanner)
            assertEquals(setOf("one"), session.scannerResults.keys)
            assertEquals(listOf("a.kt", "b.kt"), session.paths(scanner))
            val run = session.runs.getValue(scanner)
            assertTrue(run.cancelled)
            assertEquals(listOf("two did not finish"), run.problems.map { it.message })
        }
    }

    @Test fun `a changed review keeps results of unchanged files only`() {
        review(file("a.kt"), file("b.kt"), file("c.kt"))
        scanners("one")
        test { session ->
            session.runScan("")
            session.runChecks(listOf("Is there a key?"))
            session.runScanners()
            SafetySource.entries.forEach { session.finish(it) }
            assertEquals(listOf(ReviewTileStat("8", "open findings")), session.stats())

            // b changed, c left and d is new.
            review(file("a.kt"), file("b.kt", "val other = 1\n"), file("d.kt"))
            session.reviewChanged()
            until { session.findings.size == 3 }
            for (source in SafetySource.entries) {
                assertEquals(listOf("a.kt"), session.paths(source))
                assertEquals(listOf("b.kt", "d.kt"), session.unchecked(source))
                assertTrue(session.progress(source).stale)
            }
            assertEquals(listOf(ReviewTileStat("3", "open findings"), ReviewTileStat("2", "files not fully checked")), session.stats())

            // A scan of only those files joins the kept one.
            scanned.clear()
            session.runScan("", setOf("b.kt", "d.kt"))
            session.finish(llm)
            assertEquals(listOf("b.kt", "d.kt"), scanned.sorted())
            assertEquals(listOf("a.kt", "b.kt", "d.kt"), session.paths(llm))
            assertTrue(session.unchecked(llm).isEmpty())
            assertFalse(session.progress(llm).stale)
            assertTrue(session.progress(check).stale)
        }
    }

    @Test fun `a change during a run stops it and keeps what it found in unchanged files`() {
        review(file("a.kt"), file("b.kt"), file("c.kt"))
        hold("c.kt")
        test { session ->
            session.runScan("")
            until { "c.kt" in scanned && session.paths(llm).size == 2 }
            review(file("a.kt"), file("b.kt", "val other = 1\n"), file("c.kt"))
            session.reviewChanged()
            session.finish(llm)
            assertEquals(listOf("a.kt"), session.paths(llm))
            assertEquals(listOf("b.kt", "c.kt"), session.unchecked(llm))
            assertEquals(SAFETY_REVIEW_CHANGED, session.progress(llm).failure)
            assertTrue(session.progress(llm).stale)
        }
    }

    @Test fun `a new scan that is stopped does not lose earlier results`() {
        review(file("a.kt"), file("b.kt"))
        test { session ->
            session.runScan("")
            session.finish(llm)
            hold("b.kt")
            scanned.clear()
            session.runScan("")
            until { "b.kt" in scanned }
            session.stop(llm)
            session.finish(llm)
            assertEquals(listOf("a.kt", "b.kt"), session.paths(llm))
            assertEquals(listOf("a.kt", "b.kt"), session.covered(llm).sorted())
            val problems = session.runs.getValue(llm).problems
            val problem = problems.single()
            assertEquals("b.kt", problem.path)
            assertTrue(problem.message, problem.message.startsWith("Earlier results"))
        }
    }

    private fun SafetySession.saysEarlierSettings() =
        runs.getValue(llm).problems.any { it.path == null && "earlier model, prompt or limit settings" in it.message }

    private fun SafetySession.origins() = findings.filter { it.finding.source == llm }.map { it.finding.origin }.distinct()

    @Test fun `results of another model are marked and not mixed with new ones`() {
        review(file("a.kt"), file("b.kt"))
        test { session ->
            session.runScan("")
            session.finish(llm)
            assertFalse(session.saysEarlierSettings())
            model = "two"
            session.pageShown()
            until { session.saysEarlierSettings() }
            assertEquals(2, session.findings.size)

            session.runScan("", setOf("a.kt"))
            session.finish(llm)
            assertEquals(listOf("two"), session.origins())
            assertEquals(listOf("a.kt"), session.paths(llm))
            assertEquals(listOf("b.kt"), session.unchecked(llm))
            assertFalse(session.saysEarlierSettings())

            // A scan that gets nowhere does not replace results of other settings.
            model = "three"
            completionFailure = LlmApiException(500, "down", null)
            session.runScan("")
            session.finish(llm)
            assertEquals(listOf("two"), session.origins())
            assertTrue(session.saysEarlierSettings())
            assertNotNull(session.progress(llm).failure)
        }
    }

    @Test fun `saved results of another model do not join the shown ones`() {
        review(file("a.kt"), file("b.kt"))
        model = "two"
        test { session ->
            session.runScan("")
            session.finish(llm)
        }
        model = "one"
        test { session ->
            session.runScan("", setOf("a.kt"))
            session.finish(llm)
            model = "two"
            review(file("a.kt"), file("b.kt"), file("c.kt"))
            session.reviewChanged()
            session.pageShown()
            until { session.saysEarlierSettings() }
            delay(100)
            assertEquals(listOf("one"), session.origins())
            assertEquals(listOf("b.kt", "c.kt"), session.unchecked(llm))
        }
    }

    @Test fun `a finding that names no reviewed file stays until its files are scanned again`() {
        review(file("a.kt"), file("b.kt"))
        strayFinding =
            """{"path":"Gone.java","first_row":1,"last_row":1,"category":"secrets","severity":"high","title":"Stray","detail":"A key."}"""

        fun SafetySession.strays() = runs.getValue(llm).problems.filter { "Stray" in it.message }
        test(SafetyScanLimits()) { session ->
            session.runScan("")
            session.finish(llm)
            assertEquals(1, session.strays().size)
            assertNull(session.progress(llm).failure)
        }
        test(SafetyScanLimits()) { session ->
            session.pageShown()
            until { session.runs.isNotEmpty() }
            assertEquals(1, session.strays().size)
            assertTrue(session.unchecked(llm).isEmpty())
            assertFalse(session.stats().any { "not fully" in it.label })

            strayFinding = null
            session.runScan("", setOf("a.kt"))
            session.finish(llm)
            assertEquals(1, session.strays().size)
            session.runScan("")
            session.finish(llm)
            assertTrue(session.strays().isEmpty())
        }
    }

    @Test fun `an edited scanner reads as not run and a renamed one keeps its result`() {
        review(file("a.kt"), file("b.kt"))
        scanners("one")
        test { session ->
            session.runScanners()
            session.finish(scanner)
            val ran = session.scanners.first { it.id == "one" }

            fun edit(changed: ScannerConfig) = session.updateScanners(withScanner(session.scanners, changed))
            edit(ran.copy(name = "renamed", description = "new", enabled = false))
            delay(50)
            assertEquals(setOf("one"), session.scannerResults.keys)
            // The page finds the findings of a result by the name it ran under.
            assertEquals(
                listOf("one"),
                session.findings.map { it.finding.origin }.distinct(),
            )
            val shown = session.scannerResults.getValue("one")
            assertEquals("one", shown.scanner.name)
            for (changed in listOf(ran.copy(arguments = listOf("--all")), ran.copy(executable = "two"), ran.copy(timeoutSeconds = 1))) {
                edit(changed)
                until { session.scannerResults.isEmpty() }
                assertTrue(session.findings.isEmpty())
                assertNull(session.runs[scanner])
                assertEquals(listOf("one"), scannersNotRun(session.scanners, session.scannerResults))
                edit(ran)
                until { session.scannerResults.isNotEmpty() }
            }
        }
    }

    @Test fun `checks without any answer keep the results of other questions and say why`() {
        review(file("a.kt"), file("b.kt"))
        test { session ->
            session.runChecks(listOf("Is there a key?"))
            session.finish(check)
            decisionFailure = java.io.IOException("server down")
            session.runChecks(listOf("Is there a leak?"))
            session.finish(check)
            assertEquals(listOf("Is there a key?"), session.checkQuestions)
            assertEquals(listOf("a.kt", "b.kt"), session.paths(check))
            assertTrue(session.progress(check).failure.orEmpty(), "server down" in session.progress(check).failure.orEmpty())
            assertFalse(session.progress(check).stale)

            // The kept results still belong to their own questions.
            decisionFailure = null
            session.runChecks(listOf("Is there a leak?"))
            session.finish(check)
            assertEquals(listOf("Is there a leak?"), session.checkQuestions)
            assertNull(session.progress(check).failure)
        }
    }

    @Test fun `saved scans return for their focus and model only`() {
        review(file("a.kt"), file("b.kt"))
        test { session ->
            session.runScan(" leaks ")
            session.finish(llm)
            assertEquals("leaks", session.scanFocus)
        }
        assertEquals("leaks", memory.focus)
        scanned.clear()

        test { session ->
            assertTrue(session.runs.isEmpty())
            session.pageShown()
            until { session.findings.size == 2 }
            assertEquals("leaks", session.scanFocus)
            val restored = session.runs.getValue(llm)
            assertTrue(restored.problems.isEmpty())

            // Results of another focus are not mixed with the ones shown.
            session.runScan("data loss", setOf("a.kt"))
            session.finish(llm)
            assertEquals("data loss", session.scanFocus)
            assertEquals(listOf("a.kt"), session.paths(llm))
            assertEquals(listOf("b.kt"), session.unchecked(llm))
        }
        assertEquals(listOf("a.kt"), scanned.toList())

        for (change in listOf({ memory.focus = "other" }, {
            memory.focus = "leaks"
            model = "two"
        })) {
            change()
            test { session ->
                session.pageShown()
                delay(100)
                assertTrue(session.runs.isEmpty())
            }
        }
    }

    @Test fun `a restored scan of some files says so`() {
        review(file("a.kt"))
        test { session ->
            session.runScan("")
            session.finish(llm)
        }
        review(file("a.kt"), file("b.kt"))
        test { session ->
            session.pageShown()
            until { session.runs.isNotEmpty() }
            val run = session.runs.getValue(llm)
            assertTrue(run.problems.single().message, "1 of 2 files" in run.problems.single().message)
            assertEquals(listOf("b.kt"), session.unchecked(llm))
        }
    }

    @Test fun `moving the threshold asks nothing again`() {
        review(file("a.kt"), file("b.kt"))
        scoreOf = { if (it == "a.kt") 0.9 else 0.5 }
        test { session ->
            assertEquals(0.7, session.checkThreshold, 0.0)
            assertEquals(2, session.estimateChecks(listOf("Is there a key?")).requests)
            session.runChecks(listOf("Is there a key?", " Is there a  key? "))
            session.finish(check)
            assertEquals(listOf("Is there a key?"), session.checkQuestions)
            assertEquals(listOf("a.kt"), session.paths(check))
            val (key) = session.findings.single()
            session.checkThreshold = 0.4
            until { session.findings.size == 2 }
            assertTrue(session.findings.any { it.key == key })
            session.checkThreshold = 0.95
            until { session.findings.isEmpty() }
            assertEquals(2, asked.size)

            // Known answers are used again until the server changes.
            assertEquals(0, session.estimateChecks(listOf("Is there a key?")).requests)
            session.runChecks(listOf("Is there a key?"))
            session.finish(check)
            assertEquals(2, asked.size)
            decisionsServer = "remote"
            session.runChecks(listOf("Is there a key?"))
            session.finish(check)
            assertEquals(4, asked.size)
        }
    }

    @Test fun `one kind of check failing leaves the others alone`() {
        review(file("a.kt"), file("b.kt"))
        scanners("broken")
        completionFailure = LlmApiException(401, "bad key", null)
        test { session ->
            session.runScan("")
            session.runScanners()
            session.runChecks(listOf("Is there a key?"))
            SafetySource.entries.forEach { session.finish(it) }
            assertEquals(listOf("a.kt", "b.kt"), session.paths(check))
            assertNull(session.progress(check).failure)
            assertNotNull(session.progress(llm).failure)
            assertEquals(listOf("a.kt", "b.kt"), session.unchecked(llm))
            assertNotNull(session.scannerResults.getValue("broken").failure)
            assertEquals(ReviewTileStat("2", "files not fully checked"), session.stats().last())
        }
    }

    @Test fun `a large run asks first`() {
        val rows = (1..CONFIRM_REQUESTS + 20).joinToString("\n") { "val name$it = $it" }
        review(file("a.kt", rows))
        val limits =
            SafetyScanLimits(ChunkOptions(singleChars = 0, maxChars = 10, minChars = 1, maxLines = 1, minLines = 1), batchUnits = 1)
        test(limits, confirm = false) { session ->
            assertTrue(session.estimateScan().requests > CONFIRM_REQUESTS)
            session.runScan("")
            session.finish(llm)
            assertEquals(SAFETY_NOT_STARTED, session.progress(llm).failure)
            assertEquals(1, confirmations.size)
            assertTrue(scanned.isEmpty())
            assertTrue(session.runs.isEmpty())
        }
    }

    @Test fun `a scan uses the model it started with`() {
        val rows = (1..CONFIRM_REQUESTS + 20).joinToString("\n") { "val name$it = $it" }
        review(file("a.kt", rows))
        val limits =
            SafetyScanLimits(ChunkOptions(singleChars = 0, maxChars = 10, minChars = 1, maxLines = 1, minLines = 1), batchUnits = 1)
        whileConfirming = { model = "two" }
        test(limits) { session ->
            session.runScan("")
            session.finish(llm)
            assertEquals(1, confirmations.size)
            assertEquals(listOf("one"), clients)
            assertEquals(listOf("one"), session.origins())
        }
    }

    @Test fun `missing setup is told and noticed once it is there`() {
        review(file("a.kt"))
        decisionsProblem = "No key."
        test { session ->
            state.show(CanvasTabKey.SafetyPage.CHECKS)
            session.pageShown()
            until { session.checksUnavailable != null }
            assertTrue(session.checksUnavailable!!, "Settings" in session.checksUnavailable!! && "No key." in session.checksUnavailable!!)
            session.runChecks(listOf("Is there a key?"))
            session.finish(check)
            assertTrue("No key." in session.progress(check).failure!!)
            assertTrue(session.runs.isEmpty())
            decisionsProblem = null
            until { session.checksUnavailable == null }
        }
    }

    @Test fun `listeners hear of every change until their page closes`() {
        review(file("a.kt"))
        scanners("one", "two")
        test { session ->
            var calls = 0
            val page = Disposable {}
            session.addListener(page) { calls++ }
            session.runScan("")
            session.finish(llm)
            until { calls > 0 }
            val key = session.findings.single().key
            val before = calls
            session.dismiss(listOf(key), "fine")
            assertEquals(before + 1, calls)
            assertEquals("fine", session.dismissals.getValue(key).reason)
            assertEquals("0", session.stats().single().value)
            session.reopen(listOf(key))
            assertTrue(session.dismissals.isEmpty())

            val (one, two) = session.scanners
            assertNull(session.isInstalled(one))
            session.isInstalled(two)
            until { session.isInstalled(one) == true && session.isInstalled(two) == false }

            session.open(session.findings.single())
            assertEquals("a.kt", opened.single().location.path)
            assertNotNull(session.evidence("a.kt"))
            assertNull(session.evidence("gone.kt"))

            com.intellij.openapi.util.Disposer
                .dispose(page)
            val after = calls
            session.dismiss(listOf(key), null)
            assertEquals(after, calls)

            state.refreshing = true
            session.reviewChanged()
            session.runScan("")
            assertFalse(session.progress(llm).running)
        }
    }
}
