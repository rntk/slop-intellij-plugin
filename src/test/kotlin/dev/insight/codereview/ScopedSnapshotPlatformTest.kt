package dev.insight.codereview

import com.intellij.ide.highlighter.JavaFileType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.context.ContextKeys
import dev.insight.context.ContextScopeKind
import dev.insight.model.CodeFile
import dev.insight.model.SkipReason
import dev.insight.model.SkippedFile
import dev.insight.testing.awaitOnEdt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.awt.datatransfer.DataFlavor
import javax.swing.JMenuItem
import javax.swing.JPopupMenu

/** Loading the files behind scoped review views, and the picks, outlines and imports read from them. */
class ScopedSnapshotPlatformTest : BasePlatformTestCase() {
    private fun add(
        path: String,
        text: String,
    ) = myFixture.addFileToProject(path, text).virtualFile

    fun testFileListIsReadOnceEachAndRecordsWhatCouldNotBeRead() {
        val a = add("scoped/a/A.kt", "class A\n")
        val b = add("scoped/a/B.kt", "class B\n")

        val snapshot =
            awaitOnEdt {
                loadFilesSnapshot(
                    project,
                    listOf("scoped/a/B.kt", "scoped/a/A.kt", "scoped/a/B.kt", "scoped/Missing.kt"),
                    "Picked",
                    mapOf("scoped/a/A.kt" to a.path),
                )
            }

        assertEquals(listOf("scoped/a/B.kt", "scoped/a/A.kt"), snapshot.files.map { it.path })
        assertEquals(listOf(b.path, a.path), snapshot.files.map { it.absolutePath })
        assertEquals(listOf(SkippedFile("scoped/Missing.kt", SkipReason.UNREADABLE)), snapshot.skipped)
        assertEquals("scoped/a", snapshot.scope.path)
        assertEquals(listOf("scoped/a/A.kt", "scoped/a/B.kt"), snapshot.scope.filePaths)
        assertEquals("Picked", snapshot.scope.label)
    }

    fun testFileListWithNothingReadableKeepsTheRequestedPaths() {
        val snapshot = awaitOnEdt { loadFilesSnapshot(project, listOf("z.kt", "m.kt"), null) }

        assertTrue(snapshot.files.isEmpty())
        assertEquals(listOf("m.kt", "z.kt"), snapshot.scope.filePaths)
    }

    fun testSingleFileAndDirectorySnapshots() {
        val a = add("single/A.kt", "class A\n")
        add("single/inner/B.kt", "class B\n")

        val single = awaitOnEdt { loadSingleFileSnapshot(project, a) }
        assertEquals(listOf("single/A.kt"), single.files.map { it.path })
        assertEquals("A.kt", single.scope.label)
        assertEquals(listOf("single/A.kt"), single.scope.filePaths)

        val directory = awaitOnEdt { loadDirectorySnapshot(project, a.parent) }
        assertEquals(listOf("single/A.kt", "single/inner/B.kt"), directory.files.map { it.path })
    }

    fun testDeepTopicsTargetsLoadTheirFilesOrSayWhyNot() {
        val a = add("target/A.kt", "class A\n")
        val empty = add("target/logo.png", "not an image")

        fun load(target: DeepTopicsTarget) = awaitOnEdt { loadCodeTarget(project, target, null, "Deep topics") }

        val file = load(DeepTopicsTarget.File("target/A.kt", a.path, "A.kt")) as CodeTargetLoad.Loaded
        assertEquals(listOf("class A\n"), file.files.map { it.text })
        assertNull(file.snapshot)
        assertNull(file.targetLines)

        val symbol = load(DeepTopicsTarget.Symbol("target/A.kt", a.path, "A", null, 1..1, "A")) as CodeTargetLoad.Loaded
        assertEquals(1..1, symbol.targetLines)
        assertEquals("A", symbol.targetName)

        val directory = load(DeepTopicsTarget.Directory("target", a.parent.path, "target")) as CodeTargetLoad.Loaded
        assertEquals(listOf("target/A.kt"), directory.files.map { it.path })
        assertNotNull(directory.snapshot)

        val missing = load(DeepTopicsTarget.File("target/Gone.kt", "/nowhere/Gone.kt", "Gone.kt")) as CodeTargetLoad.Missing
        assertEquals("target/Gone.kt could not be found.", missing.message)

        val binary = load(DeepTopicsTarget.File("target/logo.png", empty.path, "logo.png")) as CodeTargetLoad.Missing
        assertTrue(binary.message, binary.message.startsWith("target/logo.png is "))
        assertTrue(binary.message, binary.message.endsWith(", so Deep topics skips it."))
    }

    fun testOutlinesAreParsedOnceAndShared() {
        val outlines = CodeOutlines(project, testRootDisposable)
        val file = CodeFile("O.java", "/repo/O.java", "class O {\n    void run() {}\n}\n")
        assertNull(outlines.cached(file))
        var done = 0

        outlines.load(file) { done++ }
        outlines.load(file) { done++ }
        PlatformTestUtil.waitWithEventsDispatching("Outline", { done == 2 }, 20)

        val declaration = outlines.cached(file)!!.declarations.single()
        assertEquals("O", declaration.name)
        assertEquals(listOf("run"), declaration.children.map { it.name })
        outlines.load(file) { done++ }
        assertEquals(3, done)
    }

    fun testImportsResolveToProjectDeclarationsWhenTheCapturedTextIsCurrent() {
        val dependency = add("dep/Dep.java", "package dep;\npublic class Dep {\n    public static class Inner {}\n}\n")
        val text = "package app;\n\nimport dep.Dep.Inner;\nimport java.util.List;\n\nclass Main {\n    Inner inner;\n}\n"
        val main = add("app/Main.java", text)

        fun scan(source: String) =
            ReadAction.compute<List<DeepTopicImport>, Throwable> {
                scanDeepTopicImports(project, CodeFile("app/Main.java", main.path, source), JavaFileType.INSTANCE)
            }

        val imports = scan(text)
        assertEquals(listOf(3..3, 4..4), imports.map { it.lines })
        assertEquals(listOf(3..3, 4..4), imports.map { it.statement })
        assertEquals(DeepTopicImportTarget(dependency.path, "Dep.Inner"), imports[0].target)
        assertNull(imports[1].target)

        // An older revision is parsed from its own text, without resolving against today's files.
        val older = scan("\n$text")
        assertEquals(listOf(4..4, 5..5), older.map { it.lines })
        assertEquals(listOf(null, null), older.map { it.target })

        val plain =
            ReadAction.compute<List<DeepTopicImport>, Throwable> {
                scanDeepTopicImports(project, CodeFile("notes.txt", "/nowhere/notes.txt", "import x"), PlainTextFileType.INSTANCE)
            }
        assertTrue(plain.isEmpty())
    }

    fun testPickForScopeFilesOffersTheFileOrTheWholeSet() {
        val a = CodeFile("p/A.kt", "/nowhere/p/A.kt", "val a = 1\nval b = 2\n")
        val b = CodeFile("p/B.kt", "/nowhere/p/B.kt", "val c = 3\n")
        val opened = mutableListOf<Pair<List<String>, String>>()
        val host =
            CodeContextHost(project, { listOf(a, b) }, openOnWall = { files, title -> opened.add(files.map { it.path } to title) })

        assertNull(codeFilesContextPick(host, "Nothing", emptyList()))

        val several = codeFilesContextPick(host, "Both", listOf(a, b))!!
        val scope = several.candidates.single()
        assertEquals(ContextScopeKind.CHANGE, scope.kind)
        assertEquals("Both", scope.label)
        assertEquals(listOf("p/A.kt", "p/B.kt"), scope.files)
        several.data[ContextKeys.OPEN_ON_CODE_WALL]!!.invoke(scope)
        assertEquals(listOf("p/A.kt", "p/B.kt"), opened.single().first)

        val atLine = codeFilesContextPick(host, "A", listOf(a), line = 2)!!
        assertEquals(2..2, atLine.candidates.first { it.kind == ContextScopeKind.LINE }.lines)

        val whole = codeFilesContextPick(host, "A", listOf(a))!!
        assertTrue(whole.candidates.any { it.kind == ContextScopeKind.FILE && it.path == "p/A.kt" })
        assertTrue(whole.candidates.none { it.kind == ContextScopeKind.LINE })
    }

    fun testHeatmapExportMenuCopiesTheBlocksShownWhenClicked() {
        val entries = mutableListOf<HeatExportEntry>()
        val context = HeatExportContext("query", 50, 1, null)
        val menu = JPopupMenu()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        Disposer.register(testRootDisposable) { scope.cancel() }
        populateHeatmapExportMenu(menu, project, { scope }, { false }) { entries to context }
        val items = menu.components.filterIsInstance<JMenuItem>()
        val formats = HeatmapExportFormat.entries
        assertEquals(
            formats.map { "Copy as ${it.label}" } + formats.map { "Save as ${it.label}…" },
            items.map { it.text },
        )

        entries += HeatExportEntry(HeatBlock("src/Log.kt", "/repo/src/Log.kt", "log", null, 3..3, "log()"), 0.9)
        items.first { it.text == "Copy as ${HeatmapExportFormat.PATHS_AND_LINES.label}" }.doClick()

        PlatformTestUtil.waitWithEventsDispatching(
            "The blocks should be copied",
            { CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor) == "src/Log.kt:3" },
            20,
        )
    }
}
