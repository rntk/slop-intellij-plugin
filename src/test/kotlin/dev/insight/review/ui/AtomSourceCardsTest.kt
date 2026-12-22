package dev.insight.review.ui

import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.EdtRule
import com.intellij.testFramework.RunsInEdt
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBUI
import dev.insight.codereview.CodeFile
import dev.insight.diff.ReviewFile
import dev.insight.review.ReviewSource
import dev.insight.review.atoms.AtomKind
import dev.insight.testing.descendants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import java.awt.Point
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.SwingUtilities

class AtomSourceCardsTest {
    companion object {
        @ClassRule
        @JvmField
        val application = ApplicationRule()
    }

    @get:Rule
    val edt = EdtRule()

    private val fileA = parserFile
    private val fileB = writerFile

    @Test
    @RunsInEdt
    fun `long whole diff previews offer working expand and open actions`() {
        val rows = (1..450).joinToString("\n") { "+added line $it" }
        val longPatch = "@@ -1,0 +1,450 @@\n$rows\n"
        val longFile = ReviewFile("src/Long.kt", "/repo/src/Long.kt", null, "added", longPatch, "l1")
        var opened: String? = null
        val cards = AtomSourceCards(null, null, openFile = { opened = it }) { 400 }
        val component = cards.file(longFile, 600, 1.0)
        val initialView = descendants(component).filterIsInstance<PatchView>().single()
        assertEquals(PatchView.MAX_LINES, initialView.lineCount)
        assertEquals(51, initialView.hiddenLines)

        val moreLink = descendants(component).filterIsInstance<ActionLink>().single { it.name == "atom-diff-more" }
        val openLink = descendants(component).filterIsInstance<ActionLink>().single { it.name == "atom-diff-open" }
        openLink.doClick()
        assertEquals(longFile.path, opened)

        moreLink.doClick()
        val expandedView = descendants(component).filterIsInstance<PatchView>().single()
        assertEquals(451, expandedView.lineCount)
        assertEquals(0, expandedView.hiddenLines)
        assertTrue(descendants(component).filterIsInstance<ActionLink>().none { it.name == "atom-diff-more" })
    }

    @Test
    @RunsInEdt
    fun `topic card materializes only initial files and loads remaining slots on demand`() {
        val many =
            (1..10).map { i ->
                CodeFile("src/F$i.kt", "/repo/src/F$i.kt", (1..25).joinToString("\n") { "fun f${i}_$it() = $it" })
            }
        val cache = AtomSourceIndexCache()
        val cards = AtomSourceCards(null, null, indexes = cache) { 500 }
        val component = cards.files("Core", "10 files", many, 600, 1.0)

        assertEquals(AtomSourceCards.INITIAL_FILES, descendants(component).filterIsInstance<SourceTextView>().size)
        val showLinks = descendants(component).filterIsInstance<ActionLink>().filter { it.name == "atom-file-show" }
        assertEquals(many.size - AtomSourceCards.INITIAL_FILES, showLinks.size)
        assertNull(cache.cachedTextIndex(many.first()))

        showLinks.first().doClick()
        assertEquals(AtomSourceCards.INITIAL_FILES + 1, descendants(component).filterIsInstance<SourceTextView>().size)
        assertEquals(
            many.size - AtomSourceCards.INITIAL_FILES - 1,
            descendants(component).filterIsInstance<ActionLink>().count {
                it.name ==
                    "atom-file-show"
            },
        )

        component.setSize(600, 500)
        component.doLayout()
        val scroll = component.scroll!!
        scroll.validate()
        val pos = scroll.viewport.viewPosition
        scroll.viewport.viewPosition = java.awt.Point(pos.x, pos.y + 40)
        val afterScrollCount = descendants(component).filterIsInstance<SourceTextView>().size
        assertTrue(afterScrollCount in (AtomSourceCards.INITIAL_FILES + 1) until many.size)
    }

    @Test
    @RunsInEdt
    fun `topic card widens when a lazy slot with longer lines is materialized`() {
        val shortFiles =
            (1..AtomSourceCards.INITIAL_FILES).map { i ->
                CodeFile("src/S$i.kt", "/repo/src/S$i.kt", "val a = $i")
            }
        val wideFile =
            CodeFile(
                "src/Wide.kt",
                "/repo/src/Wide.kt",
                "val veryLongLine = \"" + "x".repeat(200) + "\"",
            )
        val cards = AtomSourceCards(null, null) { 500 }
        var widenedCalls = 0
        val card =
            cards.files(
                "Core",
                "${shortFiles.size + 1} files",
                shortFiles + wideFile,
                600,
                1.0,
                onWantedWidthChanged = { widenedCalls++ },
            )
        val initialWanted = card.wantedWidth
        assertTrue(initialWanted > 0)
        assertEquals(0, widenedCalls)

        val showLink = descendants(card).filterIsInstance<ActionLink>().single { it.name == "atom-file-show" }
        showLink.doClick()

        assertTrue("Expected card.wantedWidth (${card.wantedWidth}) > initialWanted ($initialWanted)", card.wantedWidth > initialWanted)
        assertEquals(1, widenedCalls)
    }

    @Test
    fun `a deferred source preview reads in the background and publishes on the EDT`() {
        val file = CodeFile("A.kt", "/repo/A.kt", "val a = 1")
        val deferred =
            object : ReviewSource by file {
                override val textNeedsMaterialization = true
                override val text: String
                    get() {
                        check(!SwingUtilities.isEventDispatchThread())
                        return file.text
                    }
            }
        val rendered = CountDownLatch(1)
        val cards = AtomSourceCards(null, null, onSourceRendered = { rendered.countDown() }) { 500 }
        lateinit var card: AtomSourceCard
        try {
            SwingUtilities.invokeAndWait {
                card = cards.file(deferred, 600, 1.0)
                installAtomsEntryMenu(card) { javax.swing.JPopupMenu() }
                assertTrue(descendants(card).none { it is SourceTextView })
            }
            assertTrue("Source preview did not render", rendered.await(10, TimeUnit.SECONDS))
            SwingUtilities.invokeAndWait {
                val source = descendants(card).filterIsInstance<SourceTextView>().single()
                assertSame(card.componentPopupMenu, source.componentPopupMenu)
            }
        } finally {
            SwingUtilities.invokeAndWait { cards.dispose() }
        }
    }

    @Test
    @RunsInEdt
    fun `whole file cards name the file with its changed lines and open it`() {
        var opened: String? = null
        val cards = AtomSourceCards(null, null, openFile = { opened = it }) { 400 }
        val card = cards.file(fileA, 600, 1.0)
        val texts = descendants(card).filterIsInstance<javax.swing.JLabel>().map { it.text }
        assertTrue(texts.toString(), "Parser.kt" in texts && "src/" in texts && "+3" in texts && "−2" in texts)
        descendants(card).filterIsInstance<com.intellij.ui.InplaceButton>().single { it.name == "atom-card-open" }.doClick()
        assertEquals(fileA.path, opened)
    }

    @Test
    @RunsInEdt
    fun `topic files share the card's height, a long one scrolling in its own block`() {
        val long = CodeFile("src/Long.kt", "/repo/src/Long.kt", (1..400).joinToString("\n") { "val v$it = $it" })
        val short = CodeFile("src/Short.kt", "/repo/src/Short.kt", "val a = 1\n")
        val cards = AtomSourceCards(null, null) { 1400 }

        fun blockHeight(
            card: AtomSourceCard,
            file: CodeFile,
        ): Int {
            card.setSize(600, card.preferredSize.height)

            fun layOut(container: java.awt.Container) {
                container.doLayout()
                container.components.forEach { (it as? java.awt.Container)?.let(::layOut) }
            }
            layOut(card)
            return descendants(card).single { it.name == "atom-file-block:${file.path}" }.height
        }

        // A lone long file fills the card.
        val alone = cards.files("Core", "1 file", listOf(long), 600, 1.0)
        assertEquals(1400, alone.preferredSize.height)
        val aloneBlock = blockHeight(alone, long)
        assertTrue("the lone file's block is $aloneBlock px", aloneBlock > 1400 - JBUI.scale(120))

        // Two files split it, so the short one stays in view below the long one.
        val pair = cards.files("Core", "2 files", listOf(long, short), 600, 1.0)
        val longBlock = blockHeight(pair, long)
        assertTrue("the long file's block is $longBlock px", longBlock in JBUI.scale(AtomSourceCards.FILE_BLOCK_MAX_HEIGHT)..700)
        assertEquals(2, descendants(pair).filterIsInstance<SourceTextView>().size)
    }

    @Test
    @RunsInEdt
    fun `whole files use the native viewer, reused across rebuilds and released once unused`() {
        val created = mutableListOf<FakeViewer>()
        val cards = AtomSourceCards(null, null, nativeViewers = { FakeViewer().also(created::add) }) { 700 }
        val code = (1..10).map { CodeFile("src/C$it.kt", "/repo/src/C$it.kt", "val c = $it\n") }

        val first = cards.file(code[0], 600, 1.0)
        assertTrue(descendants(first).filterIsInstance<SourceTextView>().isEmpty())
        assertSame(created.single(), descendants(first).filterIsInstance<FakeViewer>().single())
        assertEquals(700, first.preferredSize.height)
        assertEquals(
            com.intellij.util.ui.JBUI
                .scale(AtomSourceCards.SOURCE_MAX_WIDTH),
            first.wantedWidth,
        )

        // A rebuild of the same card, such as on zoom, reuses its viewer.
        cards.released(first)
        val again = cards.file(code[0], 600, 1.2)
        assertEquals(1, created.size)
        assertSame(created.single(), descendants(again).filterIsInstance<FakeViewer>().single())

        // Snippets keep painting, so their cited rows stay highlighted; bare patches have no native viewer.
        cards.released(again)
        val rows = AtomSentenceRows(fileB.path, AtomKind.HUNK, listOf(3..3), wholeUnit = false)
        assertTrue(descendants(cards.snippet(fileB, rows, "write", null, 600, 1.0)).none { it is FakeViewer })

        // Changed content at the same path never takes the viewer kept for the old content.
        val edited = CodeFile(code[0].path, code[0].absolutePath, "val c = 0\n", fingerprint = "edited")
        val changed = cards.file(edited, 600, 1.0)
        assertEquals(2, created.size)
        assertNotSame(created.first(), descendants(changed).filterIsInstance<FakeViewer>().single())
        cards.released(changed)

        var previous: JComponent = cards.file(code[1], 600, 1.0)
        for (file in code.drop(2)) {
            cards.released(previous)
            previous = cards.file(file, 600, 1.0)
        }
        cards.released(previous)
        assertTrue(created.first().disposed)
        // The last card still uses its viewer; a few others wait for the reader to come back.
        assertEquals(AtomSourceCards.KEPT_VIEWERS + 1, created.count { !it.disposed })
        cards.dispose()
        assertTrue(created.all { it.disposed })
    }

    @Test
    @RunsInEdt
    fun `file header facts match before and after index cache prewarm`() {
        val patch = "--- a/src/F.kt\n+++ b/src/F.kt\n@@ -1,2 +1,3 @@\n a\n---counter\n+++counter\n+d\n"
        val diffFile = ReviewFile("src/F.kt", "/repo/src/F.kt", null, "modified", patch, "diff-fp")
        val codeFile = CodeFile("src/C.kt", "/repo/src/C.kt", "line 1\nline 2\nline 3\n", fingerprint = "code-fp")
        val cache = AtomSourceIndexCache()
        val cards = AtomSourceCards(null, null, indexes = cache) { 500 }

        fun factTexts(card: JComponent): List<String> =
            descendants(card)
                .filterIsInstance<JComponent>()
                .single { it.name == "atom-card-facts" }
                .let { container -> descendants(container).filterIsInstance<JLabel>().mapNotNull { it.text } }

        val diffFactsBefore = factTexts(cards.file(diffFile, 600, 1.0))
        val codeFactsBefore = factTexts(cards.file(codeFile, 600, 1.0))
        assertTrue(diffFactsBefore.containsAll(listOf("+2", "−1")))
        assertTrue(codeFactsBefore.contains("3 lines"))
        assertNull(cache.cachedPatchIndex(diffFile))
        assertNull(cache.cachedTextIndex(codeFile))

        cache.prewarmPatches(listOf(diffFile)) { false }
        cache.textIndex(codeFile)
        assertNotNull(cache.cachedPatchIndex(diffFile))
        assertNotNull(cache.cachedTextIndex(codeFile))

        val diffFactsAfter = factTexts(cards.file(diffFile, 600, 1.0))
        val codeFactsAfter = factTexts(cards.file(codeFile, 600, 1.0))
        assertEquals(diffFactsBefore, diffFactsAfter)
        assertEquals(codeFactsBefore, codeFactsAfter)
        cards.dispose()
    }
}
