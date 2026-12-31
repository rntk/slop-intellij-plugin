package dev.insight.review.safety.scanner

import dev.insight.model.PatchSource
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class ScannerRunnerTest {
    @get:Rule val folder = TemporaryFolder()

    private val temp: Path by lazy { folder.newFolder("tmp").toPath().toRealPath() }

    private fun source(
        name: String,
        content: () -> String?,
    ) = object : ReviewSource {
        override val path = name
        override val absolutePath = "/nowhere/$name"
        override val fingerprint = name
        override val facts = emptyList<String>()
        override val text: String? get() = content()
    }

    private fun patched(
        name: String,
        newText: String?,
        diff: String,
    ) = object : PatchSource {
        override val path = name
        override val absolutePath = "/nowhere/$name"
        override val fingerprint = name
        override val facts = emptyList<String>()
        override val patch = diff
        override val previousPath: String? = null
        override val before: String? = null
        override val after = newText
        override val fullFileText = newText
    }

    private fun deleted(name: String) = ReviewFile(name, "/nowhere/$name", null, "deleted", "@@ -1 +0,0 @@\n-x", name, "x\n", "")

    private fun scanner(
        id: String = "s",
        output: ScannerOutput = ScannerOutput.LINES,
        arguments: List<String> = listOf("{dir}"),
        workspace: ScannerWorkspace = ScannerWorkspace.SNAPSHOT,
    ) = ScannerConfig(
        id = id,
        name = id,
        executable = id,
        arguments = arguments,
        output = output,
        workspace = workspace,
        findingExitCodes = setOf(1),
    )

    private fun runner(
        trusted: Boolean = true,
        processes: ProcessRunner,
    ) = ScannerRunner(processes, { trusted }, { if (it == "missing") null else Path.of("/bin/$it") }, temp)

    private fun leftovers() = Files.list(temp).use { it.count() }

    private fun scan(
        outcome: ProcessOutcome,
        config: ScannerConfig = scanner(),
    ) = runBlocking {
        runner { outcome }.run(listOf(config), listOf(source("a.py") { "one\ntwo\n" }), null).single()
    }

    @Test
    fun scansTheReviewedTextAndDeletesIt() =
        runBlocking {
            val files =
                listOf(
                    patched("src/a.py", "x = 1\neval(y)\n", "@@ -1 +1,2 @@\n x = 1\n+eval(y)"),
                    deleted("gone.py"),
                    patched("empty.py", "", "@@ -1 +0,0 @@\n-x"),
                    patched("omitted.py", null, "@@ -1 +1 @@\n-x\n+y"),
                    source("lazy.py") { error("changed on disk") },
                    source("../escape.py") { "no" },
                    source("/etc/escape.py") { "no" },
                    source(".git/config") { "no" },
                )
            var seen: ProcessSpec? = null
            val result =
                runner { spec ->
                    seen = spec
                    assertEquals("x = 1\neval(y)\n", Files.readString(spec.directory.resolve("src/a.py")))
                    assertFalse(Files.exists(spec.directory.resolve("gone.py")))
                    assertFalse(Files.exists(spec.directory.resolve("omitted.py")))
                    assertEquals("", Files.readString(spec.directory.resolve("empty.py")))
                    assertFalse(Files.exists(spec.directory.parent.resolve("escape.py")))
                    ProcessOutcome(1, "${spec.directory}/src/a.py:2: eval in ${spec.directory}/src/a.py\nsrc/a.py:1: old\nother.py:1: x\n")
                }.run(listOf(scanner()), files, null).single()

            assertNull(result.failure)
            val (added, kept) = result.run.findings
            assertEquals("src/a.py:2", added.location.label)
            assertEquals("eval(y)", added.excerpt)
            assertEquals("eval in src/a.py", added.title)
            assertEquals("s", added.origin)
            assertEquals(true, added.onChangedLine)
            assertEquals(false, kept.onChangedLine)
            assertEquals(
                listOf("gone.py", "omitted.py", "lazy.py", "../escape.py", "/etc/escape.py", ".git/config", null),
                result.run.problems.map { it.path },
            )
            val deletion = result.run.problems.first()
            assertEquals("Not scanned: the file was deleted", deletion.message)
            val last = result.run.problems.last()
            assertTrue("1 finding outside" in last.message)
            assertEquals("/bin/s", checkNotNull(seen).command.first())
            assertEquals(0, leftovers())
        }

    @Test
    fun deletionOnlySnapshotSkipsTheScanner() =
        runBlocking {
            val result =
                runner { throw AssertionError("must not run") }
                    .run(listOf(scanner()), listOf(deleted("gone.py")), null)
                    .single()

            assertEquals("s did not run: there is no file to scan", result.failure)
            val problem = result.run.problems.last()
            assertEquals("gone.py", problem.path)
            assertEquals("Not scanned: the file was deleted", problem.message)
            assertNull(result.diagnostics)
        }

    @Test
    fun deletesLinksWithoutFollowingThem() =
        runBlocking {
            val outside = folder.newFolder("outside").toPath()
            Files.writeString(outside.resolve("keep.txt"), "keep")
            runner { spec ->
                Files.createSymbolicLink(spec.directory.resolve("link"), outside)
                ProcessOutcome(0)
            }.run(listOf(scanner()), listOf(source("a.py") { "x" }), null)
            assertEquals(0, leftovers())
            assertTrue(Files.exists(outside.resolve("keep.txt")))
        }

    @Test
    fun warnsAboutReviewedScannerConfigs() =
        runBlocking {
            val files = listOf(source("a.py") { "x" }, source("sub/.gitleaks.toml") { "x" })
            val result = runner { ProcessOutcome(0) }.run(listOf(scanner()), files, null).single()
            assertNull(result.failure)
            assertEquals(listOf("sub/.gitleaks.toml"), result.run.problems.map { it.path })
        }

    @Test
    fun readsTheReportFileAndSubstitutesPerArgument() =
        runBlocking {
            val config = scanner(output = ScannerOutput.SARIF, arguments = listOf("--out={output}", "{dir}/...", "a b; rm"))
            val result =
                runner { spec ->
                    assertEquals("${spec.directory}/...", spec.command[2])
                    assertEquals("a b; rm", spec.command[3])
                    val sarif = """{"runs":[{"results":[]}]}"""
                    Files.writeString(Path.of(spec.command[1].removePrefix("--out=")), sarif)
                    ProcessOutcome(0, "noise")
                }.run(listOf(config), listOf(source("a.py") { "x" }), null).single()
            assertNull(result.failure)
            assertTrue(result.run.problems.isEmpty())
            assertTrue(checkNotNull(result.diagnostics).commandLine.endsWith("'a b; rm'"))
        }

    @Test
    fun failuresAreNeverNoFindings() {
        val sarif = scanner(output = ScannerOutput.SARIF)
        val empty = """{"runs":[{"results":[]}]}"""
        assertNotNull(scan(ProcessOutcome(2, "")).failure)
        assertNotNull(scan(ProcessOutcome(0, ""), sarif).failure)
        assertNotNull(scan(ProcessOutcome(0, "{"), sarif).failure)
        assertNotNull(scan(ProcessOutcome(1, empty), sarif).failure)
        assertNotNull(scan(ProcessOutcome(1, "")).failure)
        assertNotNull(scan(ProcessOutcome(0, "Traceback")).failure)
        assertNotNull(scan(ProcessOutcome(null, timedOut = true)).failure)
        assertNotNull(scan(ProcessOutcome(0, "a.py:1: x", stdoutTruncated = true)).failure)
        assertNotNull(scan(ProcessOutcome(0), scanner(arguments = listOf("{output}"))).failure)
        assertNull(scan(ProcessOutcome(0, empty), sarif).failure)
        assertNull(scan(ProcessOutcome(0, "")).failure)
        val partial = scan(ProcessOutcome(3, "a.py:1: x", stderr = "boom"))
        assertEquals(1, partial.run.findings.size)
        val first = partial.run.problems.first()
        assertEquals("s failed with exit code 3", first.message)
        assertEquals("boom", partial.diagnostics?.stderrTail)
        assertEquals(0, leftovers())
    }

    @Test
    fun oneFailureDoesNotStopTheOthers() =
        runBlocking {
            val results =
                runner { spec ->
                    if (spec.command.first().endsWith("bad")) throw java.io.IOException("cannot start")
                    ProcessOutcome(0)
                }.run(listOf(scanner("missing"), scanner("bad"), scanner("good")), listOf(source("a") { "x" }), null)
            assertEquals(listOf(true, true, false), results.map { it.failure != null })
            assertTrue(results[1].failure!!.contains("cannot start"))
        }

    @Test
    fun untrustedProjectRunsNothing() =
        runBlocking {
            val result =
                runner(trusted = false) { error("must not run") }
                    .run(listOf(scanner()), listOf(source("a") { "x" }), null)
                    .single()
            assertTrue(result.failure!!.contains("untrusted"))
        }

    @Test
    fun cancellationDeletesTheSnapshot() =
        runBlocking {
            val started = CompletableDeferred<Path>()
            val run =
                async(Dispatchers.Default) {
                    runner { spec ->
                        started.complete(spec.directory)
                        awaitCancellation()
                    }.run(listOf(scanner()), listOf(source("a") { "x" }), null)
                }
            val directory = started.await()
            assertTrue(Files.exists(directory.resolve("a")))
            run.cancelAndJoin()
            assertFalse(Files.exists(directory))
            assertEquals(0, leftovers())
        }

    @Test
    fun projectWorkspaceKeepsOnlyReviewedFiles() =
        runBlocking {
            val project = folder.newFolder("project").toPath().toRealPath()
            Files.writeString(project.resolve("same.go"), "a\nb\n")
            Files.writeString(project.resolve("edited.go"), "new\n")
            val files =
                listOf(
                    source("same.go") { "a\nb\n" },
                    patched("edited.go", "old\n", "@@ -0,0 +1 @@\n+old"),
                    source("absent.go") { "x" },
                )
            val result =
                runner { spec ->
                    assertEquals(project, spec.directory)
                    ProcessOutcome(1, "$project/same.go:2: x\nedited.go:1: y\nunreviewed.go:1: z\n")
                }.run(listOf(scanner(workspace = ScannerWorkspace.PROJECT)), files, project).single()
            assertNull(result.failure)
            assertEquals(listOf("same.go:2", "edited.go"), result.run.findings.map { it.location.label })
            assertEquals(listOf("b", ""), result.run.findings.map { it.excerpt })
            val edited = result.run.findings.last()
            assertNull(edited.onChangedLine)
            assertEquals(listOf("edited.go", "absent.go", null), result.run.problems.map { it.path })
            assertTrue(Files.exists(project.resolve("same.go")))
        }

    @Test
    fun sarifLocationsAreBoundedByTheReviewedSource() {
        fun result(
            message: String,
            region: String,
        ) = """{"message":{"text":"$message"},"locations":[{"physicalLocation":{
            "artifactLocation":{"uri":"a.py"},"region":{$region}
        }}]}"""
        val results =
            listOf(
                result("past end", """"startLine":2,"endLine":2147483647"""),
                result("past source", """"startLine":3"""),
                result("reversed", """"startLine":2,"endLine":1"""),
                result("invalid end", """"startLine":1,"endLine":2147483648"""),
                result("column one", """"startLine":1,"endLine":2,"endColumn":1"""),
            ).joinToString(",")
        val report = """{"runs":[{"results":[$results]}]}"""

        val run = scan(ProcessOutcome(0, report), scanner(output = ScannerOutput.SARIF)).run

        assertEquals(listOf(2..2, null, null, null, 1..1), run.findings.map { it.location.lines })
        assertEquals(listOf("two", "", "", "", "one"), run.findings.map { it.excerpt })
    }

    @Test
    fun suppressedResultsAndAnUnsuccessfulRunAreProblems() {
        fun result(extra: String = "") =
            """{"message":{"text":"x"},"locations":[{"physicalLocation":{"artifactLocation":{"uri":"a.py"}}}]$extra}"""
        val suppressed = result(""","suppressions":[{"kind":"inSource"}]""")
        val report =
            """{"runs":[{"invocations":[{"executionSuccessful":false}],"results":[${result()},$suppressed,$suppressed]}]}"""

        val run = scan(ProcessOutcome(0, report), scanner(output = ScannerOutput.SARIF)).run

        assertEquals(1, run.findings.size)
        assertEquals(
            listOf(
                "s reports that its run did not succeed, so it may not have checked everything",
                "s: 2 results are marked as suppressed and not listed",
            ),
            run.problems.map { it.message },
        )
    }
}
