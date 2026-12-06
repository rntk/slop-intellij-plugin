package dev.insight.review.wall

import dev.insight.review.FileSummaries
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WallCardStoreTest {
    private data class FakeSource(
        override val path: String,
        override val absolutePath: String = "/project/$path",
        override val text: String = "",
        override val fingerprint: String = text,
        override val facts: List<String> = emptyList(),
    ) : ReviewSource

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

    private fun fakeBlock(
        file: FakeSource,
        maxLines: Int = WALL_MAX_LINES,
        maxSkim: Int = WALL_MAX_SKIM_LINES,
    ): WallBlock {
        val parsed = wallSourceLines(file.text, maxLines = maxOf(maxLines, maxSkim))
        val lines = parsed.take(maxLines)
        val more = parsed.drop(maxLines)
        val total = countWallSourceLines(file.text)
        val hidden = (total - lines.size).coerceAtLeast(0)
        val loadMore: ((Int) -> WallBlock)? =
            if (hidden > more.size) {
                { next -> fakeBlock(file, maxLines, maxOf(maxSkim, next)) }
            } else {
                null
            }
        return WallBlock(file.path, file.path, "$total lines", lines, hidden, more, loadMore)
    }

    private fun expandFake(
        file: FakeSource,
        current: WallBlock,
        targetLine: Int,
    ): WallBlock? {
        if (wallTargetRow(current.lines, targetLine..targetLine)?.exact == true) return null
        val expanded = wallExpandBlockForLine(current, targetLine)
        if (expanded !== current) return expanded
        if (current.hiddenLines <= current.more.size || targetLine > MAX_ADDED_BLOCK_LINES) return null
        val needed = minOf(MAX_ADDED_BLOCK_LINES, maxOf(WALL_MAX_LINES, current.lines.size, targetLine + 50))
        return fakeBlock(file, needed, maxOf(WALL_MAX_SKIM_LINES, needed)).takeIf { it.lines.size > current.lines.size }
    }

    @Test fun `show caches unchanged blocks and invalidates cache and expansions on file or scope change`() {
        var builds = 0
        var lastContent: WallContent? = null
        val store =
            WallCardStore<FakeSource>(
                isDiffWall = false,
                addedSourceBadge = "outside scope",
                buildBlock = { f ->
                    builds++
                    fakeBlock(f)
                },
                expandScopeBlock = ::expandFake,
                onChanged = { lastContent = it },
            )

        val scope1 = WallScope(null, "All")
        val a1 = FakeSource("a.kt", text = numberedText(500))
        val b1 = FakeSource("b.kt", text = "fun b() {}\n")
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

        val b2 = FakeSource("b.kt", text = "fun b2() {}\n")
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
        val a2 = FakeSource("a.kt", text = numberedText(500) + "// edited\n")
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
                FakeSource("base.kt", text = "base"),
                FakeSource("extra.kt", text = "extra v1"),
            )
        var lastContent: WallContent? = null
        val store =
            WallCardStore<FakeSource>(
                isDiffWall = false,
                addedSourceBadge = "outside scope",
                buildBlock = { fakeBlock(it) },
                expandScopeBlock = ::expandFake,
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
                FakeSource("base.kt", text = "base"),
                FakeSource("extra.kt", text = "extra v2"),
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
                FakeSource("base.kt", text = "base"),
                FakeSource("extra.kt", text = "extra v2"),
                FakeSource("proj.kt", text = "proj in scope"),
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
        val base = FakeSource("base.kt", text = "base")
        val extra = FakeSource("extra.kt", text = numberedText(500))
        val store =
            WallCardStore<FakeSource>(
                isDiffWall = false,
                addedSourceBadge = "outside scope",
                buildBlock = { fakeBlock(it) },
                expandScopeBlock = ::expandFake,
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
        val base = FakeSource("base.kt", text = numberedText(3_000))
        val store =
            WallCardStore<FakeSource>(
                isDiffWall = false,
                addedSourceBadge = "outside scope",
                buildBlock = { fakeBlock(it) },
                expandScopeBlock = ::expandFake,
                onChanged = {},
            )
        store.show(WallScope(null, "All"), listOf(base), FileSummaries())
        store.addProjectSource(AddedWallSource("big.kt", "/project/big.kt", numberedText(3_000)))

        // Scope file: within more, then past WALL_MAX_SKIM_LINES.
        assertTrue(store.ensureLineLoaded("base.kt", 420))
        assertTrue(store.blockForPath("base.kt")!!.lines.any { it.new == 420 })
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
