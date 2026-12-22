package dev.insight.callgraph

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.SmartPointerManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import dev.insight.graph.CallDirection
import dev.insight.graph.CallGraphResult
import dev.insight.graph.RelationKind
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async

class ProjectGraphPlatformTest : LightJavaCodeInsightFixtureTestCase() {
    private lateinit var service: PsiFile
    private lateinit var util: PsiFile

    override fun setUp() {
        super.setUp()
        util = myFixture.addFileToProject("Util.java", "class Util {\n    static void format() {}\n}\n")
        service =
            myFixture.addFileToProject(
                "Service.java",
                """
                class Service {
                    Util util;
                    void run() {
                        helper();
                        helper();
                        Util.format();
                        missing();
                    }
                    void helper() {}
                }
                """.trimIndent() + "\n",
            )
    }

    private fun <T> read(block: () -> T): T = ReadAction.compute<T, Throwable> { block() }

    /** Runs a suspending call off the EDT while the test thread dispatches the events it waits for. */
    private fun <T> await(block: suspend () -> T): T =
        runBlockingWithTimeout {
            val result = async(Dispatchers.Default) { block() }
            while (!result.isCompleted) {
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                Thread.onSpinWait()
            }
            result.await()
        }

    private fun method(name: String): PsiElement =
        read {
            listOf(service, util)
                .flatMap { ProjectGraphAnalyzer.declarations(it) }
                .first { it !is PsiFile && (it as? PsiNamedElement)?.name == name }
        }

    private fun CallGraphResult.names() = graph.nodes.map { it.name }.toSet()

    private fun CallGraphResult.links() =
        graph.edges.map { Triple(graph.nodes[it.caller].name, graph.nodes[it.callee].name, it.kind) }.toSet()

    private fun CallGraphResult.calls() =
        occurrences
            .map { call ->
                Triple(graph.nodes[call.owner].name, call.expression, call.targets.map { graph.nodes[it].name })
            }.sortedBy { it.toString() }

    private fun label(name: String) = read { CallGraphAnalyzer.describe(project, method(name), 0, 0).name }

    fun testCalleesAndCallersFollowResolvedCalls() {
        val run = method("run")
        val helper = method("helper")
        read {
            assertEquals(listOf(helper, method("format")), CallGraphAnalyzer.callees(run, includeLibraries = false))
            assertEquals(listOf(run), CallGraphAnalyzer.callers(helper, 10))
            assertEquals(run, CallGraphAnalyzer.findFunction(run.lastChild))
            assertNull(CallGraphAnalyzer.findFunction(service))
            val node = CallGraphAnalyzer.describe(project, helper, 4, 1)
            assertEquals("Service.java:9", node.location)
            assertTrue(node.inProject)
            assertEquals(4, node.id)
        }
    }

    fun testExploringFromAMethodReachesBothDirections() {
        val pointer = read { SmartPointerManager.getInstance(project).createSmartPsiElementPointer(method("helper")) }
        val result = await { project.service<CallGraphService>().build(pointer, CallGraphRequest(CallDirection.CALLERS)) }!!
        assertEquals(2, result.graph.nodes.size)
        assertEquals(listOf(0, -1), result.graph.nodes.map { it.level })
        assertFalse(result.graph.truncated)
    }

    fun testTheApplicationGraphIsReusedUntilCodeChanges() {
        val graphs = project.service<CallGraphService>()
        val first = await { graphs.currentProject() }
        assertSame(first, await { graphs.currentProject() })
        val helper = label("helper")
        assertTrue(Triple(label("run"), helper, RelationKind.CALL) in first.links())
        edit(util, "static void format() {}", "static void format() {}\n    static void more() { format(); }")
        val second = await { graphs.currentProject() }
        assertNotSame(first, second)
        assertEquals(first.graph.nodes.size + 1, second.graph.nodes.size)
    }

    private fun edit(
        file: PsiFile,
        old: String,
        new: String,
    ) {
        val documents = PsiDocumentManager.getInstance(project)
        WriteCommandAction.runWriteCommandAction(project) {
            val document = documents.getDocument(file)!!
            val at = document.text.indexOf(old)
            document.replaceString(at, at + old.length, new)
            documents.commitDocument(document)
        }
    }

    private fun buildInSteps(
        previous: ProjectGraphSnapshot?,
        onSnapshot: (ProjectGraphSnapshot) -> Unit = {},
    ) = await {
        ProjectGraphAnalyzer.buildInSteps(project, previous = previous, onSnapshot = onSnapshot) { block ->
            ReadAction.run<Throwable> { block() }
        }
    }

    fun testReplayingAnUnchangedOrEditedSnapshotMatchesAFreshBuild() {
        var snapshot: ProjectGraphSnapshot? = null
        val first = buildInSteps(null) { snapshot = it }
        val fresh = read { ProjectGraphAnalyzer.build(project) }
        assertEquals(fresh.names(), first.names())
        assertEquals(fresh.links(), first.links())
        assertTrue("missing();" in service.text && first.graph.nodes.any { it.unresolved })

        val replayed = buildInSteps(snapshot)
        assertEquals(first.links(), replayed.links())
        assertEquals(first.calls(), replayed.calls())

        edit(util, "static void format() {}", "static void format() {}\n    static void more() { format(); }")
        val incremental = buildInSteps(snapshot)
        val rebuilt = read { ProjectGraphAnalyzer.build(project) }
        assertEquals(rebuilt.names(), incremental.names())
        assertEquals(rebuilt.links(), incremental.links())
        assertEquals(rebuilt.calls(), incremental.calls())
    }

    fun testAFileSetKeepsBoundaryDeclarationsOutsideIt() {
        val result = read { ProjectGraphAnalyzer.buildFileSet(project, listOf(service)) }
        val format = label("format")
        assertTrue(format in result.names())
        assertTrue(Triple(label("run"), format, RelationKind.CALL) in result.links())
        assertTrue(result.links().any { it.second == format && it.third == RelationKind.CONTAINS })
    }

    fun testAScopeBuildFoldsOrResolvesItsFunctions() {
        val type = method("Service")
        val folded = read { ProjectGraphAnalyzer.buildScope(project, type) }
        assertTrue(folded.occurrences.isEmpty())
        val resolved = read { ProjectGraphAnalyzer.buildScope(project, method("run"), foldFunctions = false) }
        assertEquals(listOf("helper();", "helper();").size, resolved.occurrences.count { it.expression == "helper" })
        val declarations = read { ProjectGraphAnalyzer.buildScope(project, type, declarationsOnly = true) }
        assertTrue(declarations.occurrences.isEmpty())
        assertTrue(declarations.links().all { it.third == RelationKind.CONTAINS })
    }

    fun testNodeLineRangesCoverTheRequestedFiles() {
        val result = read { ProjectGraphAnalyzer.build(project) }
        val path = service.virtualFile.path
        val ranges = read { nodeLineRanges(project, result, setOf(path)) }
        val helper = result.graph.nodes.first { it.name == label("helper") }
        assertEquals(path to (9..9), ranges[helper.id])
        assertTrue(ranges.values.all { it.first == path })
        assertTrue(read { nodeLineRanges(project, result, emptySet()) }.isEmpty())
    }
}
