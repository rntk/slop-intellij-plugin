package dev.insight.diff.walk

import dev.insight.llm.Completion
import dev.insight.prompts.Prompts
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class WalkScopeTest {
    private val files = RenameFixture.files
    private val hunks = walkHunks(files)

    private val renameStep =
        toolCall(
            "record_step",
            """{"title":"Rename loadUser to fetchUser",
        "explanation":"`loadUser` became `fetchUser`; every caller follows.",
        "root":"src/User.kt#1","hunks":["src/A.kt#1","src/B.kt#1","src/test/UserTest.kt#1"],"covered":["src/A.kt#1","src/B.kt#1"],
        "links":[{"from":"src/User.kt#1","to":"src/A.kt#1","relation":"causes","reason":"calls the renamed fetchUser"},
                 {"from":"src/User.kt#1","to":"src/B.kt#1","relation":"causes","reason":"calls the renamed fetchUser"},
                 {"from":"src/User.kt#1","to":"src/test/UserTest.kt#1","relation":"tests","reason":"asserts fetchUser"}]}""",
        )

    private suspend fun whole(): Walkthrough {
        val ledger = WalkLedger(hunks)
        ledger.recordStep(
            "Rename",
            "loadUser became fetchUser.",
            "src/User.kt#1",
            listOf("src/A.kt#1", "src/B.kt#1", "src/test/UserTest.kt#1"),
            listOf(
                WalkLink("src/User.kt#1", "src/A.kt#1", WalkRelation.CAUSES, "calls it"),
                WalkLink("src/User.kt#1", "src/B.kt#1", WalkRelation.CAUSES, "calls it"),
                WalkLink("src/User.kt#1", "src/test/UserTest.kt#1", WalkRelation.TESTS, "asserts it"),
            ),
            listOf("src/A.kt#1", "src/B.kt#1"),
        )
        ledger.markStandalone("src/User.kt#2", "Adds a TTL.")
        return ledger.markComplete()
    }

    @Test fun `picked lines select the hunks they overlap on their side`() {
        fun ids(
            lines: IntRange?,
            before: Boolean = false,
        ) = walkScopeHunks(hunks, "src/User.kt", lines, before).map { it.id }
        assertEquals(listOf("src/User.kt#1"), ids(2..2))
        assertEquals(listOf("src/User.kt#2"), ids(21..21))
        assertEquals(listOf("src/User.kt#2"), ids(22..22, before = true))
        assertEquals(listOf("src/User.kt#1", "src/User.kt#2"), ids(1..30))
        assertEquals(emptyList<String>(), ids(10..12))
        assertEquals(listOf("src/User.kt#1", "src/User.kt#2"), ids(null))
        // A whole-file hunk matches any lines.
        assertEquals(listOf("images/logo.png#1"), walkScopeHunks(hunks, "images/logo.png", 5..5, false).map { it.id })
    }

    @Test fun `the scope key tells picks of the same hunk apart by lines`() {
        val hunk = WalkScope("Hunk", listOf("src/User.kt#1"))
        val line = WalkScope("Line 2", listOf("src/User.kt#1"), path = "src/User.kt", lines = 2..2)
        assertNotEquals(hunk.key, line.key)
        assertEquals("src/User.kt:2 (after)", line.linesText)
    }

    @Test fun `a whole walkthrough cut to a pick keeps what it reaches within the hops`() =
        runBlockingWithTimeout<Unit> {
            val walk = whole()
            val scope = WalkScope("Call in a", listOf("src/A.kt#1"))
            assertEquals(
                mapOf("src/A.kt#1" to 0, "src/User.kt#1" to 1, "src/B.kt#1" to 2, "src/test/UserTest.kt#1" to 2),
                walk.distancesFrom(scope.hunks),
            )

            val two = walk.scopedTo(scope)
            assertEquals(scope, two.scope)
            assertEquals(listOf("src/User.kt#1", "src/A.kt#1", "src/B.kt#1", "src/test/UserTest.kt#1"), two.hunks.map { it.id })
            assertEquals(listOf("S1"), two.steps.map { it.id })
            assertEquals(3, two.links.size)
            assertEquals(4, two.coverage().total)
            assertTrue(two.missingHunks().isEmpty())

            val one = walk.scopedTo(scope, maxHops = 1)
            assertEquals(listOf("src/User.kt#1", "src/A.kt#1"), one.hunks.map { it.id })
            assertEquals(listOf("src/User.kt#1", "src/A.kt#1"), one.step("S1")!!.hunks)
            assertEquals(1, one.links.size)
        }

    @Test fun `a cut root starts its step at the first kept hunk`() =
        runBlockingWithTimeout<Unit> {
            val walk = whole()
            val cut = walk.scopedTo(WalkScope("Test", listOf("src/test/UserTest.kt#1"), hops = 0))
            assertEquals(listOf("src/test/UserTest.kt#1"), cut.hunks.map { it.id })
            assertEquals("src/test/UserTest.kt#1", cut.step("S1")!!.rootHunk)
        }

    @Test fun `a scoped run walks only what the pick reaches`() =
        runBlockingWithTimeout<Unit> {
            val model = RoutedModel(main = listOf(renameStep, Completion("Recorded the rename."), Completion("Nothing new.")))
            val updates = mutableListOf<Walkthrough>()
            val progress = mutableListOf<WalkProgress>()
            val scope = WalkScope("Function a · A.kt", listOf("src/A.kt#1"), path = "src/A.kt", lines = 6..6)
            val result =
                WalkthroughWorkflow(model::complete, null, Prompts.BUNDLED, options = WalkOptions(maxFollowUps = 0).scoped())
                    .run(files, "HEAD → Working tree", scope = scope, onUpdate = { updates += it }, onProgress = { progress += it })

            assertTrue(result.complete)
            assertEquals(scope, result.scope)
            assertEquals(result, updates.last())
            // Before any turn only the pick is listed, pending.
            assertEquals(listOf("src/A.kt#1"), updates.first().hunks.map { it.id })
            assertEquals(listOf("src/User.kt#1", "src/A.kt#1", "src/B.kt#1", "src/test/UserTest.kt#1"), result.hunks.map { it.id })
            assertTrue(result.steps.none { it.kind == WalkStepKind.UNLINKED })
            assertEquals(4, progress.last().total)

            // The pick first, then the hunk one link away; covered sites and hunks two links away are never seeds.
            val turns = model.turnMessages
            assertEquals(2, turns.size)
            for (part in listOf(scope.label, "hunk src/A.kt#1", "src/A.kt:6 (after)")) assertTrue(part, turns[0].contains(part))
            assertTrue(turns[0].contains("Seed hunk for this turn: src/A.kt#1"))
            assertFalse(turns[0].contains("Pending hunks"))
            assertTrue(turns[1].contains("Seed hunk for this turn: src/User.kt#1"))
            assertTrue(turns[1].contains("already in steps"))
        }

    @Test fun `a failing scoped run shows the pick as not linked`() =
        runBlockingWithTimeout<Unit> {
            val result =
                WalkthroughWorkflow(
                    { throw IOException("model down") },
                    null,
                    Prompts.BUNDLED,
                    options = WalkOptions(maxConsecutiveFailures = 1),
                ).run(files, "", scope = WalkScope("Hunk", listOf("src/User.kt#2")))
            assertEquals(listOf("src/User.kt#2"), result.hunks.map { it.id })
            assertEquals(HunkStatus.UNLINKED, result.statusOf("src/User.kt#2"))
            assertEquals(listOf(WalkStepKind.UNLINKED), result.steps.map { it.kind })
        }

    @Test fun `a cut keeps the notes of the hunks it keeps`() {
        val step =
            WalkStep(
                "S1",
                "Rename",
                "x",
                "src/User.kt#1",
                listOf("src/User.kt#1", "src/A.kt#1"),
                notes = mapOf("src/User.kt#1" to "Renames.", "src/A.kt#1" to "Calls it."),
            )
        val walk = Walkthrough(walkHunks(RenameFixture.files), listOf(step))
        val cut = walk.scopedTo(WalkScope("A", listOf("src/A.kt#1"), hops = 0))
        assertEquals(mapOf("src/A.kt#1" to "Calls it."), cut.step("S1")!!.notes)
    }
}
