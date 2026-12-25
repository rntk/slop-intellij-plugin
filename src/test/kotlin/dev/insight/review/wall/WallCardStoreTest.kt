package dev.insight.review.wall

import dev.insight.codereview.codeWallBlock
import dev.insight.codereview.codeWallExpandBlock
import dev.insight.model.CodeFile
import dev.insight.model.PatchSource
import dev.insight.review.FileSummaries
import dev.insight.review.WallBlock
import dev.insight.review.WallScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WallCardStoreTest {
    private data class FakePatchSource(
        override val path: String,
        override val previousPath: String? = null,
        override val absolutePath: String = "/project/$path",
        override val patch: String = "",
        override val before: String? = null,
        override val after: String? = null,
        override val fullFileText: String? = after ?: before,
        override val fingerprint: String = patch,
        override val facts: List<String> = emptyList(),
    ) : PatchSource

    private fun numberedText(lines: Int): String = (1..lines).joinToString("") { "line $it\n" }

    private fun source(
        path: String,
        text: String,
    ) = CodeFile(path, "/project/$path", text)

    @Test fun `show caches unchanged blocks and invalidates cache and expansions on file or scope change`() {
        var builds = 0
        var lastContent: WallContent? = null
        val store =
            WallCardStore<CodeFile>(
                isDiffWall = false,
                addedSourceBadge = "outside scope",
                buildBlock = { f ->
                    builds++
                    codeWallBlock(f)
                },
                expandScopeBlock = ::codeWallExpandBlock,
                onChanged = { lastContent = it },
            )

        val scope1 = WallScope(null, "All")
        val a1 = source("a.kt", numberedText(500))
        val b1 = source("b.kt", "fun b() {}\n")
        store.show(scope1, listOf(a1, b1), FileSummaries())

        val blockA1 = store.blockForPath("a.kt")!!
        val blockB1 = store.blockForPath("b.kt")!!
        assertEquals(2, builds)

        // Same scope & unchanged files: cache hits, no extra buildBlock calls.
        store.show(scope1, listOf(a1, b1), FileSummaries(texts = mapOf("a.kt" to "summary")))
        assertSame(blockA1, store.blockForPath("a.kt"))
        assertSame(blockB1, store.blockForPath("b.kt"))
        assertEquals(2, builds)

        // Expand a.kt, then change b.kt only: a.kt keeps expansion, b.kt rebuilds.
        assertTrue(store.ensureLineLoaded("a.kt", 420))
        val expandedA = store.blockForPath("a.kt")!!
        assertTrue(expandedA.lines.size >= 420)

        val b2 = source("b.kt", "fun b2() {}\n")
        store.show(scope1, listOf(a1, b2), FileSummaries())
        assertSame(expandedA, store.blockForPath("a.kt"))
        assertEquals(
            "fun b2() {}",
            store
                .blockForPath("b.kt")!!
                .lines
                .single()
                .text,
        )
        assertEquals(3, builds)

        // Changing a.kt drops its expansion and rebuilds.
        val a2 = source("a.kt", numberedText(500) + "// edited\n")
        store.show(scope1, listOf(a2, b2), FileSummaries())
        assertEquals(WALL_MAX_LINES, store.blockForPath("a.kt")!!.lines.size)

        // Changing scope clears cache and expanded blocks.
        val scope2 = WallScope(listOf("a.kt"), "Subset")
        store.show(scope2, listOf(a2), FileSummaries())
        assertNotNull(lastContent)
        assertEquals(listOf("a.kt"), lastContent!!.allPaths)
    }

    @Test fun `show reconciles added scope files and added project sources`() {
        var snapshot =
            listOf(
                source("base.kt", "base"),
                source("extra.kt", "extra v1"),
            )
        var lastContent: WallContent? = null
        val store =
            WallCardStore<CodeFile>(
                isDiffWall = false,
                addedSourceBadge = "outside scope",
                buildBlock = { codeWallBlock(it) },
                expandScopeBlock = ::codeWallExpandBlock,
                allFiles = { snapshot },
                onChanged = { lastContent = it },
            )

        val scope1 = WallScope(listOf("base.kt"), "Subset")
        store.show(scope1, listOf(snapshot[0]), FileSummaries())
        assertEquals("extra.kt", store.ensureCard("extra.kt", null, null))
        assertTrue(store.isAddedCard("extra.kt"))
        assertFalse(store.isAddedSource("extra.kt"))
        assertEquals(listOf("base.kt", "extra.kt"), lastContent!!.allPaths)

        store.addProjectSource(AddedWallSource("proj.kt", "/project/proj.kt", "proj"))
        assertTrue(store.isAddedCard("proj.kt"))
        assertTrue(store.isAddedSource("proj.kt"))
        assertEquals(listOf("base.kt", "extra.kt", "proj.kt"), lastContent!!.allPaths)

        // Update extra.kt in snapshot: addedScopeFiles refreshes; proj.kt stays while not in snapshot.
        snapshot =
            listOf(
                source("base.kt", "base"),
                source("extra.kt", "extra v2"),
            )
        store.show(scope1, listOf(snapshot[0]), FileSummaries())
        assertEquals(
            "extra v2",
            store
                .blockForPath("extra.kt")!!
                .lines
                .single()
                .text,
        )
        assertTrue(store.isAddedCard("proj.kt"))

        // When extra.kt enters base files and proj.kt enters snapshot, both are pruned from added maps.
        snapshot =
            listOf(
                source("base.kt", "base"),
                source("extra.kt", "extra v2"),
                source("proj.kt", "proj in scope"),
            )
        store.show(scope1, listOf(snapshot[0], snapshot[1]), FileSummaries())
        assertFalse(store.isAddedCard("extra.kt"))
        assertFalse(store.isAddedCard("proj.kt"))
        assertFalse(store.isAddedSource("proj.kt"))

        // Scope change clears added cards.
        store.addProjectSource(AddedWallSource("other.kt", "/project/other.kt", "other"))
        store.show(WallScope(null, "All"), snapshot, FileSummaries())
        assertFalse(store.isAddedCard("other.kt"))
    }

    @Test fun `wallPathFor, previousPaths, and ensureCard resolve normalized, absolute, and renamed paths`() {
        val renamed = FakePatchSource("src/NewName.kt", previousPath = "src/OldName.kt", absolutePath = "/repo/src/NewName.kt")
        val base = FakePatchSource("src/Base.kt", absolutePath = "/repo/src/Base.kt")
        val snapshot = listOf(base, renamed)
        val store =
            WallCardStore<FakePatchSource>(
                isDiffWall = true,
                addedSourceBadge = "not in diff",
                buildBlock = { WallBlock(it.path, it.path, "", emptyList(), 0) },
                expandScopeBlock = { _, _, _ -> null },
                allFiles = { snapshot },
                onChanged = {},
            )
        store.show(WallScope(listOf(base.path), "Subset"), listOf(base), FileSummaries())
        store.addProjectSource(AddedWallSource("lib/Helper.kt", "/repo/lib/Helper.kt", "fun h() {}"))

        assertEquals(mapOf("src/OldName.kt" to "src/NewName.kt"), store.previousPaths())
        assertEquals("src/NewName.kt", store.wallPathFor("src/OldName.kt", null))
        assertEquals("src/NewName.kt", store.wallPathFor("other.kt", "/repo/src/NewName.kt"))
        assertEquals("lib/Helper.kt", store.wallPathFor("Helper.kt", "/repo/lib/Helper.kt"))
        assertEquals("unknown/File.kt", store.wallPathFor("./unknown//File.kt", null))

        assertEquals("src/NewName.kt", store.ensureCard("src/OldName.kt", null, null))
        assertTrue(store.isAddedCard("src/NewName.kt"))
        assertNull(store.ensureCard("missing.kt", null, null))
    }

    @Test fun `removeAdded removes added cards and ignores base files`() {
        var changes = 0
        val base = source("base.kt", "base")
        val extra = source("extra.kt", numberedText(500))
        val store =
            WallCardStore<CodeFile>(
                isDiffWall = false,
                addedSourceBadge = "outside scope",
                buildBlock = { codeWallBlock(it) },
                expandScopeBlock = ::codeWallExpandBlock,
                allFiles = { listOf(base, extra) },
                onChanged = { changes++ },
            )
        store.show(WallScope(listOf("base.kt"), "Subset"), listOf(base), FileSummaries())
        store.ensureCard("extra.kt", null, 420..420)
        store.addProjectSource(AddedWallSource("proj.kt", "/project/proj.kt", "fun p() {}"))

        val beforeRemoveBase = changes
        store.removeAdded("base.kt")
        assertEquals(beforeRemoveBase, changes)
        assertNotNull(store.blockForPath("base.kt"))

        store.removeAdded("extra.kt")
        assertFalse(store.isAddedCard("extra.kt"))
        assertNull(store.blockForPath("extra.kt"))

        store.removeAdded("proj.kt")
        assertFalse(store.isAddedCard("proj.kt"))
        assertNull(store.blockForPath("proj.kt"))
    }

    @Test fun `ensureLineLoaded expands scope files and added project sources past skim cap`() {
        val base = source("base.kt", numberedText(3_000))
        val store =
            WallCardStore<CodeFile>(
                isDiffWall = false,
                addedSourceBadge = "outside scope",
                buildBlock = { codeWallBlock(it) },
                expandScopeBlock = ::codeWallExpandBlock,
                onChanged = {},
            )
        store.show(WallScope(null, "All"), listOf(base), FileSummaries())
        store.addProjectSource(AddedWallSource("big.kt", "/project/big.kt", numberedText(3_000)))

        // Scope files expand through expandScopeBlock.
        assertTrue(store.ensureLineLoaded("base.kt", 2_500))
        assertTrue(store.blockForPath("base.kt")!!.lines.any { it.new == 2_500 })
        assertFalse(store.ensureLineLoaded("base.kt", 2_500))

        // Added project source: within more, then past WALL_MAX_SKIM_LINES.
        assertTrue(store.ensureLineLoaded("big.kt", 420))
        assertTrue(store.blockForPath("big.kt")!!.lines.any { it.new == 420 })
        assertTrue(store.ensureLineLoaded("big.kt", 2_500))
        assertTrue(store.blockForPath("big.kt")!!.lines.any { it.new == 2_500 })
    }
}
