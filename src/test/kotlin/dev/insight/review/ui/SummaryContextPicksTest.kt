package dev.insight.review.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.SourceSide
import dev.insight.codereview.DeepTopicSource
import dev.insight.codereview.codeFile
import dev.insight.context.CodeContext
import dev.insight.context.ContextKeys
import dev.insight.context.ContextScopeKind
import dev.insight.context.LinkedFile
import dev.insight.diff.ReviewFile
import dev.insight.review.PatchSource
import dev.insight.review.RadarSymbolKind
import dev.insight.review.SummaryNode
import dev.insight.review.TreeRailCard
import dev.insight.review.buildSummaryTree
import dev.insight.review.constructs.ConstructKind
import dev.insight.review.constructs.ConstructRange

class SummaryContextPicksTest : BasePlatformTestCase() {
    private val text = "class A {\n    fun run() {\n        work()\n    }\n}\n"
    private val a = codeFile("src/A.kt", text)
    private val b = codeFile("src/B.kt", "fun b() = 2\n")
    private val byPath = listOf(a, b).associateBy { it.path }

    private fun unit(
        path: String,
        lines: IntRange,
        kind: RadarSymbolKind? = RadarSymbolKind.FUNCTION,
    ) = DeepTopicSource(
        path = "$path#run",
        filePath = path,
        absolutePath = "/project/$path",
        qualifiedName = "A.run",
        symbolKind = kind,
        lines = lines,
        fileText = text,
        text = "fun run() {",
        symbolCounts = null,
        fingerprint = path,
    )

    fun testOneDeclarationLeadsItsFilesScopesAndOpensOnTheCanvasAtItsLines() {
        val opened = mutableListOf<SummaryNode>()
        val pick = deepTopicContextPick(project, "Running", listOf(unit(a.path, 2..4)), byPath, openOnCanvas = opened::add)!!

        val symbol = pick.candidates.first()
        assertEquals(ContextScopeKind.SYMBOL, symbol.kind)
        assertEquals("Function A.run", symbol.label)
        assertEquals("run", symbol.symbol?.name)
        assertEquals("fun run() {", symbol.text)
        assertEquals(2..4, symbol.lines)
        pick.data[ContextKeys.OPEN_ON_CANVAS]!!.invoke(symbol.copy(lines = null))
        assertEquals(listOf("src/A.kt" to 2..4), opened.map { it.path to it.lines })
    }

    fun testAFileLevelUnitOffersOnlyTheFilesScopes() {
        val pick = deepTopicContextPick(project, "Running", listOf(unit(a.path, 2..4, kind = null)), byPath)!!

        assertEquals("Summary source", pick.candidates.first().label)
        assertEquals("    fun run() {\n        work()\n    }", pick.candidates.first().text)
    }

    fun testDeclarationsInSeveralFilesMakeOneChangeScopeLinkingEachFilesFirstLines() {
        val units = listOf(unit(a.path, 2..4), unit(a.path, 1..5), unit(b.path, 1..1))

        val pick = deepTopicContextPick(project, "Running", units, byPath)!!

        val scope = pick.candidates.single()
        assertEquals(ContextScopeKind.CHANGE, scope.kind)
        assertEquals("Running", scope.label)
        assertEquals(listOf("src/A.kt", "src/B.kt"), scope.files)
        assertEquals(
            listOf(LinkedFile(a.path, a.absolutePath, 2..4), LinkedFile(b.path, b.absolutePath, 1..1)),
            pick.data[ContextKeys.LINKED_FILES],
        )
        assertNull(deepTopicContextPick(project, "Running", units, emptyMap()))
    }

    private val patch = "@@ -1 +1 @@\n-old\n+new\n"

    /** A change known only by its patch, as a diff without snapshots is. */
    private fun patchOnly(name: String): PatchSource =
        object : PatchSource {
            override val path = name
            override val absolutePath = "/project/$name"
            override val fingerprint = name
            override val facts = emptyList<String>()
            override val text: String = this@SummaryContextPicksTest.patch
            override val patch = this@SummaryContextPicksTest.patch
            override val previousPath: String? = null
            override val before: String? = null
            override val after: String? = null
            override val fullFileText: String? = null
        }

    fun testAPatchOnlyFileOffersItsDiffAndSeveralOfThemOneChange() {
        val one = patchOnly("src/P.kt")
        val two = patchOnly("src/Q.kt")
        val data = dev.insight.context.ContextData()

        val diff = singleFilePickerScopes(project, one, data).single()
        assertEquals(ContextScopeKind.FILE_DIFF, diff.kind)
        assertEquals(patch, diff.text)
        assertTrue(diff.isPatch)

        val tree = buildSummaryTree(listOf(one, two))
        val scopes = summaryPickerScopes(project, tree.nodes[0], listOf(one, two), data)
        assertEquals(ContextScopeKind.DIRECTORY, scopes.single().kind)
        assertTrue(scopes.single().isPatch)
        val topicScopes = summaryPickerScopes(project, tree.nodes[0].copy(isTopicBranch = true), listOf(one, two), data)
        assertEquals(ContextScopeKind.CHANGE, topicScopes.single().kind)
        assertEquals("2 files", topicScopes.single().label)
        assertEquals(listOf("src/P.kt", "src/Q.kt"), topicScopes.single().files)
    }

    fun testAnOccurrenceInAPatchOnlyFileQuotesItsSummaryAheadOfTheDiff() {
        val occurrence = ConstructRange(1, 1, ConstructKind.TRY_CATCH, "catch (e)", "swallows the error")

        val scopes = constructOccurrencePickerScopes(project, patchOnly("src/P.kt"), occurrence, dev.insight.context.ContextData())

        assertEquals(listOf(ContextScopeKind.SELECTION, ContextScopeKind.FILE_DIFF), scopes.map(CodeContext::kind))
        assertEquals("swallows the error", scopes[0].text)
        assertEquals("Try / Catch: catch (e)", scopes[0].label)
        assertEquals(listOf(SourceSide.BEFORE, SourceSide.BEFORE), scopes.map { it.side })
    }

    fun testATreeCardOfOneFileOpensThatFileOnTheCanvas() {
        val opened = mutableListOf<SummaryNode>()
        val card = TreeRailCard("0:core", "Core", "Core > Run", "Core", 0, setOf(a.path), null)

        val pick = treeRailCardContextPick(project, card, listOf(a, b), buildSummaryTree(listOf(a, b)), openOnCanvas = opened::add)!!

        pick.data[ContextKeys.OPEN_ON_CANVAS]!!.invoke(pick.candidates.first().copy(lines = 3..3))
        assertEquals(listOf("src/A.kt" to 3..3), opened.map { it.path to it.lines })
    }

    fun testWallOpenersReceiveOnlyTheFilesOfTheChosenScope() {
        val changed = ReviewFile("src/C.kt", "/project/src/C.kt", null, "modified", patch, "c", "old\n", "new\n")
        val opened = mutableListOf<Pair<List<String>, String>>()
        val data = dev.insight.context.ContextData()
        putReviewWallOpeners(data, listOf(a, b, changed)) { files, label -> opened += files.map { it.path } to label }
        val scope =
            CodeContext(
                ContextScopeKind.CHANGE,
                "Picked",
                null,
                null,
                null,
                SourceSide.CURRENT,
                "",
                files = listOf(b.path, changed.path),
            )

        data[ContextKeys.OPEN_ON_CODE_WALL]!!.invoke(scope)
        data[ContextKeys.OPEN_ON_DIFFS_WALL]!!.invoke(scope)
        data[ContextKeys.OPEN_ON_CODE_WALL]!!.invoke(scope.copy(files = emptyList()))

        assertEquals(listOf(listOf("src/B.kt") to "Picked", listOf("src/C.kt") to "Picked"), opened)
    }
}
