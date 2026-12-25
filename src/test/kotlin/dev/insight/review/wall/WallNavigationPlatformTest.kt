package dev.insight.review.wall

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.ActionLink
import dev.insight.codereview.CodeWallContent
import dev.insight.codereview.CodeWallView
import dev.insight.context.ContextSummaryActions
import dev.insight.diff.DIFFS_WALL_LABELS
import dev.insight.diff.DiffsWallContent
import dev.insight.diff.DiffsWallView
import dev.insight.model.CodeFile
import dev.insight.model.ReviewFile
import dev.insight.model.SummaryKind
import dev.insight.review.FileSummaries
import dev.insight.review.ReviewedFiles
import dev.insight.review.WallBlock
import dev.insight.review.WallLine
import dev.insight.review.WallScope
import dev.insight.testing.descendants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JScrollPane
import javax.swing.KeyStroke

class WallNavigationPlatformTest : BasePlatformTestCase() {
    override fun tearDown() {
        try {
            resetSavedWallModes()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testProjectWallRehighlightsOnApplicationColorChangesUntilDisposed() {
        var requests = 0
        val wall =
            WallView(
                DIFFS_WALL_LABELS,
                openLine = { _, _ -> },
                showAll = {},
                chats = null,
                highlighter =
                    WallHighlighter {
                        requests++
                        null
                    },
                openOnCanvas = null,
                onContext = null,
                summarize = null,
                cardWidthScale = 1.0,
                links = WallLinkSupport(project),
            )
        val owner = Disposer.newDisposable(testRootDisposable)
        Disposer.register(owner, wall)
        val block = WallBlock("A.kt", "A.kt", "", listOf(WallLine.source(1, "val a = 1")), 0)
        val publisher = ApplicationManager.getApplication().messageBus.syncPublisher(EditorColorsManager.TOPIC)
        val scheme = EditorColorsManager.getInstance().globalScheme

        wall.show(WallContent(WallScope(null, "All files"), listOf(block)))
        val blockView = wall.blocks.single()
        assertEquals(1, requests)
        publisher.globalSchemeChange(scheme)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals(2, requests)

        publisher.globalSchemeChange(scheme)
        Disposer.dispose(owner)
        assertNull(blockView.parent)
        publisher.globalSchemeChange(scheme)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals(2, requests)
    }

    fun testEditorFallbackWithoutLinkHostOpensTheFile() {
        val outside = myFixture.addFileToProject("src/Outside.kt", "fun outside() = 1\n").virtualFile
        val editors = FileEditorManager.getInstance(project)
        val wall = linkWall(WallLinkSupport(project))
        try {
            editors.openFiles.forEach(editors::closeFile)
            wall.show(linkContent(listOf("src/A.kt")))

            wall.followLink("src/A.kt", "src/Outside.kt", outside.path, 1..1)
            PlatformTestUtil.waitWithEventsDispatching("The link should open in the editor", { outside in editors.openFiles }, 10)
            assertEquals(listOf("src/A.kt"), wall.blocks.map { it.block.path })
        } finally {
            editors.openFiles.forEach(editors::closeFile)
            Disposer.dispose(wall)
        }
    }

    fun testLinkOpeningInTheEditorLeavesTheLayoutUnfrozen() {
        assertFalse("No source to add", layoutFrozenAfterLink(LinkedCard.NONE))
        assertFalse("Source declined", layoutFrozenAfterLink(LinkedCard.DECLINED))
    }

    fun testLinkAddingACardFreezesTheLayoutBeforeItJoins() {
        assertTrue("Card from the scope", layoutFrozenAfterLink(LinkedCard.FROM_SCOPE))
        assertTrue("Card from the project", layoutFrozenAfterLink(LinkedCard.FROM_PROJECT))
    }

    private enum class LinkedCard { NONE, DECLINED, FROM_SCOPE, FROM_PROJECT }

    /** Follows a link to a file off the wall, narrows the page, and tells whether the cards stayed where they were. */
    private fun layoutFrozenAfterLink(card: LinkedCard): Boolean {
        val path = "src/$card.kt"
        val outside = myFixture.addFileToProject(path, "fun outside() = 1\n").virtualFile
        val paths = listOf("src/A.kt", "src/B.kt", "src/C.kt", "src/D.kt")
        val editors = FileEditorManager.getInstance(project)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        lateinit var wall: WallView
        val linkHost =
            object : WallLinkHost {
                override val isDiffWall = false

                override fun scopePaths() = paths

                override fun wallPathFor(
                    path: String,
                    absolutePath: String?,
                ) = normalizeWallPath(path)

                override fun ensureCard(
                    path: String,
                    absolutePath: String?,
                    lines: IntRange?,
                ): String? {
                    if (card != LinkedCard.FROM_SCOPE) return null
                    wall.show(linkContent(paths + path))
                    return path
                }

                override suspend fun loadProjectSource(
                    path: String,
                    absolutePath: String?,
                    lines: IntRange?,
                ) = if (card == LinkedCard.NONE) null else AddedWallSource(path, absolutePath, "fun outside() = 1\n")

                override fun addProjectSource(source: AddedWallSource): String? {
                    if (card == LinkedCard.DECLINED) return null
                    wall.show(linkContent(paths + source.path))
                    return source.path
                }

                override fun ensureLineLoaded(
                    path: String,
                    targetLine: Int,
                ) = false

                override fun isAddedCard(path: String) = false
            }
        wall = linkWall(WallLinkSupport(project = project, coroutineScope = scope, linkHost = linkHost))
        try {
            editors.openFiles.forEach(editors::closeFile)
            wall.show(linkContent(paths))
            val page = JScrollPane(wall.card)
            page.setSize(2400, 900)
            layoutTree(page)
            // Logical bounds, so revealing the new card may zoom.
            val before = paths.map(wall::cachedLayoutRect)

            wall.followLink("src/A.kt", path, outside.path, 1..1)
            val added = card == LinkedCard.FROM_SCOPE || card == LinkedCard.FROM_PROJECT
            PlatformTestUtil.waitWithEventsDispatching("The link should be followed", {
                if (added) wall.blocks.any { it.block.path == path } else outside in editors.openFiles
            }, 10)
            page.setSize(500, 900)
            layoutTree(page)

            return before == paths.map(wall::cachedLayoutRect)
        } finally {
            editors.openFiles.forEach(editors::closeFile)
            Disposer.dispose(wall)
            scope.cancel()
        }
    }

    private fun linkWall(links: WallLinkSupport) =
        WallView(
            DIFFS_WALL_LABELS,
            openLine = { _, _ -> },
            showAll = {},
            chats = null,
            highlighter = null,
            openOnCanvas = null,
            onContext = null,
            summarize = null,
            cardWidthScale = 1.0,
            links = links,
        )

    private fun linkContent(paths: List<String>) =
        WallContent(WallScope(null, "All files"), paths.map { WallBlock(it, it, "", listOf(WallLine.source(1, "val a = 1")), 0) })

    fun testCodeWallViewRequestsAndShowsOnDemandSummary() {
        val requested = mutableListOf<String>()
        val files = listOf(CodeFile("src/A.kt", "/p/src/A.kt", "fun a() = 1\n"))
        val scope = WallScope(null, "All files")
        var available = false
        lateinit var wall: CodeWallView
        wall =
            CodeWallView(
                openFile = { _, _ -> },
                showAllFiles = {},
                project = project,
                summaryActions =
                    ContextSummaryActions(
                        available = { path, kind -> available && path == "src/A.kt" && kind == SummaryKind.FILE },
                        generate = { path, kind ->
                            assertEquals(SummaryKind.FILE, kind)
                            available = false
                            requested += path
                            wall.show(CodeWallContent(scope, files, FileSummaries(pending = setOf(path))))
                            true
                        },
                    ),
            )
        try {
            wall.show(CodeWallContent(scope, files))
            val pane = JScrollPane(wall.card)
            pane.setSize(1200, 800)
            layoutTree(pane)
            val surface =
                wall.view.blocks
                    .first()
                    .parent as JComponent
            assertTrue(
                wall.view.blocks
                    .first()
                    .active,
            )
            val toggle = surface.actionMap.get(surface.inputMap.get(KeyStroke.getKeyStroke("S")))!!
            assertFalse(toggle.isEnabled)
            pressKey(surface, "S")
            assertTrue(requested.isEmpty())

            available = true
            assertTrue(toggle.isEnabled)
            pressKey(surface, "S")
            assertEquals(listOf("src/A.kt"), requested)
            assertTrue(
                wall.view.blocks
                    .first()
                    .showsSummary,
            )
            assertTrue(toggle.isEnabled)

            wall.show(CodeWallContent(scope, files, FileSummaries(mapOf("src/A.kt" to "Returns 1."))))
            assertTrue(
                wall.view.blocks
                    .first()
                    .showsSummary,
            )
            pressKey(surface, "S")
            pressKey(surface, "S")
            assertTrue(
                wall.view.blocks
                    .first()
                    .showsSummary,
            )
            assertEquals(listOf("src/A.kt"), requested)
        } finally {
            Disposer.dispose(wall)
        }
    }

    fun testWallWithoutReviewSupportOffersNoViewedControls() {
        val wall = DiffsWallView({ _, _ -> }, {}, project = project)
        try {
            wall.show(DiffsWallContent(WallScope(null, "All changes"), changedFiles("src/A.kt")))
            val pane =
                JScrollPane(wall.card).apply {
                    setSize(1200, 800)
                    layoutTree(this)
                }
            val links = descendants(pane).filterIsInstance<ActionLink>()
            assertFalse(links.single { it.name == "diffs-wall-unviewed" }.isVisible)
            assertFalse(links.single { it.name == "diffs-wall-mark-all-viewed" }.isVisible)
            val block = wall.view.blocks.first()
            assertNull(block.viewedToggle)
            assertTrue(
                block.buildMenu().components.filterIsInstance<JMenuItem>().none {
                    it.text == "Mark Viewed" || it.text == "Mark Unviewed"
                },
            )
        } finally {
            Disposer.dispose(wall)
        }
    }

    private fun changedFiles(vararg paths: String) =
        paths.map { ReviewFile(it, "/repo/$it", "old\n", "modified", "@@ -1 +1 @@\n-old\n+new\n", "1") }

    fun testViewedToggleAndUnviewedFilterInCardsAndSkimModes() {
        myFixture.addFileToProject("src/Extra.kt", "fun extra() = 1\n")
        val files = changedFiles("src/A.kt", "src/B.kt", "docs/C.md")
        val reviewed = ReviewedFiles().apply { restore(files) }
        val scope = WallScope(null, "All changes")
        val wall =
            DiffsWallView(
                { _, _ -> },
                {},
                project = project,
                review = WallReviewSupport(reviewed::isReviewed, { path, value -> reviewed.set(listOf(path), value) }),
            )
        try {
            wall.show(DiffsWallContent(scope, files))
            val pane =
                JScrollPane(wall.card).apply {
                    setSize(1200, 800)
                    layoutTree(this)
                }
            val surface =
                wall.view.blocks
                    .first()
                    .parent as JComponent
            val unviewedLink = descendants(pane).filterIsInstance<ActionLink>().single { it.name == "diffs-wall-unviewed" }
            val markAllLink = descendants(pane).filterIsInstance<ActionLink>().single { it.name == "diffs-wall-mark-all-viewed" }
            assertTrue(unviewedLink.isVisible)
            assertEquals("Only unviewed", unviewedLink.text)
            assertTrue(markAllLink.isVisible)
            assertEquals("Mark all viewed", markAllLink.text)

            val first = wall.view.blocks.first()
            val toggle = first.viewedToggle!!
            leftPress(first, toggle.centerX.toInt(), toggle.centerY.toInt())
            assertTrue(reviewed.isReviewed("src/A.kt"))
            assertTrue(first.isViewed)

            // Menu item toggles viewed state back and forth.
            first
                .buildMenu()
                .components
                .filterIsInstance<JMenuItem>()
                .single { it.text == "Mark Unviewed" }
                .doClick()
            assertFalse(reviewed.isReviewed("src/A.kt"))
            first
                .buildMenu()
                .components
                .filterIsInstance<JMenuItem>()
                .single { it.text == "Mark Viewed" }
                .doClick()
            assertTrue(reviewed.isReviewed("src/A.kt"))

            // Added non-diff source cards cannot be marked viewed.
            wall.view.followLink(null, "src/Extra.kt", null, null)
            PlatformTestUtil.waitWithEventsDispatching("Extra.kt card", { wall.view.blocks.any { it.block.path == "src/Extra.kt" } }, 10)
            layoutTree(pane)
            val extra = wall.view.blocks.single { it.block.path == "src/Extra.kt" }
            assertNull(extra.viewedToggle)

            // Batch mark all viewed/unviewed ignores non-diff cards and updates link text.
            assertEquals("Mark all viewed", markAllLink.text)
            markAllLink.doClick()
            layoutTree(pane)
            assertTrue(files.all { reviewed.isReviewed(it.path) })
            assertFalse(reviewed.isReviewed("src/Extra.kt"))
            assertEquals("Mark all unviewed", markAllLink.text)
            markAllLink.doClick()
            layoutTree(pane)
            assertTrue(files.none { reviewed.isReviewed(it.path) })
            assertEquals("Mark all viewed", markAllLink.text)

            // Mark src/A.kt viewed again, then filter to unviewed files.
            wall.view.blocks
                .first()
                .buildMenu()
                .components
                .filterIsInstance<JMenuItem>()
                .single { it.text == "Mark Viewed" }
                .doClick()
            assertTrue(reviewed.isReviewed("src/A.kt"))

            // Filtering hides viewed files and updates header link text.
            unviewedLink.doClick()
            layoutTree(pane)
            assertTrue(wall.view.showOnlyUnviewed)
            assertEquals("Show viewed", unviewedLink.text)
            assertEquals(listOf("src/B.kt", "docs/C.md", "src/Extra.kt"), wall.view.blocks.map { it.block.path })

            // Switch to Skim mode and mark the active file viewed with V: it disappears live.
            pressKey(surface, "M")
            layoutTree(pane)
            assertEquals(WallMode.SKIM, wall.view.mode)
            wall.view.revealBlock(
                wall.view.blocks
                    .first()
                    .block.path,
                null,
            ) // the added Extra card was activated by following its link
            assertTrue(
                wall.view.blocks
                    .first()
                    .active,
            )
            pressKey(surface, "V")
            layoutTree(pane)
            assertTrue(reviewed.isReviewed("src/B.kt"))
            assertEquals(listOf("docs/C.md", "src/Extra.kt"), wall.view.blocks.map { it.block.path })

            // Marking the last diff file viewed leaves only non-diff or empty message when no added cards exist.
            pressKey(surface, "V")
            layoutTree(pane)
            assertTrue(reviewed.isReviewed("docs/C.md"))
            // Without Extra.kt, empty unviewed message is shown.
            wall.show(DiffsWallContent(WallScope(null, "Just diffs"), files))
            layoutTree(pane)
            assertTrue(wall.view.blocks.isEmpty())
            assertEquals("No unviewed files.", wall.view.emptyWallMessage())

            // Batch mark all unviewed/viewed while filtered restores and clears the wall live.
            assertEquals("Mark all unviewed", markAllLink.text)
            markAllLink.doClick()
            layoutTree(pane)
            assertTrue(files.none { reviewed.isReviewed(it.path) })
            assertEquals(files.map { it.path }, wall.view.blocks.map { it.block.path })
            assertEquals("Mark all viewed", markAllLink.text)
            markAllLink.doClick()
            layoutTree(pane)
            assertTrue(files.all { reviewed.isReviewed(it.path) })
            assertTrue(wall.view.blocks.isEmpty())
            assertEquals("Mark all unviewed", markAllLink.text)

            unviewedLink.doClick()
            layoutTree(pane)
            assertFalse(wall.view.showOnlyUnviewed)
            assertEquals("Only unviewed", unviewedLink.text)
            assertEquals(files.map { it.path }, wall.view.blocks.map { it.block.path })
        } finally {
            Disposer.dispose(wall)
        }
    }
}
