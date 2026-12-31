package dev.insight.diff.walk.ui

import dev.insight.diff.walk.RenameFixture
import dev.insight.diff.walk.WalkedFixture
import dev.insight.linkedtext.ReportLink
import dev.insight.linkedtext.ReportTargetKind
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolMention
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WalkLinkNavigationTest {
    private val board = WalkBoard({ WalkSize(100, 100) }, { WalkSize(100, 50) })
    private var walkthrough = WalkedFixture.finished
    private val openedHunks = mutableListOf<String>()
    private val openedFiles = mutableListOf<String>()
    private val navigation =
        WalkLinkNavigation(
            { board },
            walkthrough = { walkthrough },
            files = { RenameFixture.files },
            reviewPaths = { listOf("src/User.kt", "src/A.kt") },
            openHunk = { openedHunks += it },
            openFile = { path, absolutePath, lines, column -> openedFiles += "$path|$absolutePath|$lines|$column" },
        )

    private fun fileLink(
        vararg candidates: String,
        lines: IntRange? = null,
    ) = ReportLink(0, "link", ReportTargetKind.FILE, candidates.toList(), lines)

    private fun declaration(
        path: String,
        line: Int,
    ) = SymbolCandidate("fetchUser", null, null, path, "/p/$path", line, 5)

    @Test fun `a link opens the hunk spanning its lines and the editor for lines no hunk shows`() {
        val navigator = navigation.textNavigator(null)
        navigator.openFile("src/User.kt", null, 21..21, null)
        assertEquals(listOf(WalkedFixture.TTL), openedHunks)
        navigator.openFile("src/User.kt", "/p/src/User.kt", 500..501, 3)
        navigator.openFile("src/Elsewhere.kt", null, null, null)
        assertEquals(listOf(WalkedFixture.TTL), openedHunks)
        assertEquals(listOf("src/User.kt|/p/src/User.kt|500..501|3", "src/Elsewhere.kt|null|null|null"), openedFiles)
    }

    @Test fun `a file link without lines prefers the file's card on the canvas`() {
        val navigator = navigation.textNavigator(null)
        navigator.openFile("src/User.kt", null, null, null)
        board.openHunk(WalkedFixture.TTL)
        navigator.openFile("src/User.kt", null, null, null)
        assertEquals(listOf(WalkedFixture.DECL, WalkedFixture.TTL), openedHunks)
    }

    @Test fun `a declaration opens its hunk or its place in the editor`() {
        val navigator = navigation.textNavigator(null)
        val mention = SymbolMention(0, 9, "fetchUser")
        navigator.openDeclaration(declaration("src/User.kt", 2), mention)
        navigator.openDeclaration(declaration("src/Other.kt", 7), mention)
        assertEquals(listOf(WalkedFixture.DECL), openedHunks)
        assertEquals(listOf("src/Other.kt|/p/src/Other.kt|7..7|5"), openedFiles)
    }

    @Test fun `files rank by the text's own card, then the canvas, then the diff`() {
        board.openHunk(WalkedFixture.B)
        val navigator = navigation.textNavigator(WalkedFixture.DECL)
        assertEquals("src/User.kt", navigator.defaultFile())
        assertEquals(listOf("src/User.kt", "src/B.kt"), navigator.contextFiles())
        assertEquals(
            listOf("src/User.kt", "src/B.kt", "src/A.kt", "lib/X.kt"),
            navigator.rankFiles(listOf("lib/X.kt", "src/A.kt", "src/B.kt", "src/User.kt")),
        )
        assertEquals("src/B.kt", navigator.preferredFile(listOf("lib/X.kt", "src/A.kt", "src/B.kt")))
        assertNull("Two files as relevant as each other", navigator.preferredFile(listOf("src/A.kt", "src/New.kt")))
        assertNull("None in the diff", navigator.preferredFile(listOf("lib/X.kt")))
        assertNull(navigator.preferredFile(emptyList()))
    }

    @Test fun `only a declaration with a card on the canvas is shown`() {
        val navigator = navigation.textNavigator(null)
        val candidates = listOf(declaration("src/Other.kt", 7), declaration("src/User.kt", 2))
        assertNull(navigator.shown(candidates))
        board.openHunk(WalkedFixture.DECL)
        assertEquals(candidates[1], navigator.shown(candidates))
    }

    @Test fun `a file link's tooltip says where clicking leads`() {
        val navigator = navigation.textNavigator(null)

        fun tooltip(link: ReportLink) = navigator.linkTooltip(link)!!
        assertTrue(tooltip(fileLink("src/A.kt", lines = 6..6)).contains("in diff · Click to add card"))
        board.openHunk(WalkedFixture.A)
        assertTrue(tooltip(fileLink("src/A.kt", lines = 6..6)).contains("on canvas · Click to show"))
        assertTrue(tooltip(fileLink("lib/X.kt")).contains("Click to open"))
        assertNull("An unresolved choice has the default tooltip", navigator.linkTooltip(fileLink("lib/X.kt", "lib/Y.kt")))
    }

    @Test fun `a navigator follows the walkthrough shown now`() {
        val navigator = navigation.textNavigator(WalkedFixture.DECL)
        walkthrough = walkthrough.copy(hunks = emptyList())
        assertNull(navigator.defaultFile())
        navigator.openFile("src/User.kt", null, 2..2, null)
        assertTrue(openedHunks.isEmpty())
        assertEquals(1, openedFiles.size)
    }
}
