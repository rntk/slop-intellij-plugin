package dev.insight.diff.walk

import dev.insight.agent.ToolInputException
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WalkLedgerTest {
    private val updates = mutableListOf<Walkthrough>()
    private val ledger = WalkLedger(walkHunks(RenameFixture.files)) { updates += it }
    private val root = "src/User.kt#1"
    private val a = "src/A.kt#1"
    private val b = "src/B.kt#1"
    private val test = "src/test/UserTest.kt#1"

    private fun causes(to: String) = WalkLink(root, to, WalkRelation.CAUSES, "calls the renamed fetchUser")

    @Test fun `record step links root and hunks and covers mechanical sites`() =
        runBlockingWithTimeout<Unit> {
            val change =
                ledger.recordStep(
                    "Rename loadUser",
                    "`loadUser` is now `fetchUser`.",
                    root,
                    listOf(a, b, test),
                    listOf(causes(a), causes(b), WalkLink(root, test, WalkRelation.TESTS, "asserts fetchUser")),
                    covered = listOf(a, b),
                )
            assertEquals("S1", change.step.id)
            assertEquals(listOf(root, a, b, test), change.step.hunks)
            assertEquals(4, change.newlyHandled)
            assertEquals(3, change.linksAdded)
            val walk = ledger.snapshot()
            assertEquals(HunkStatus.LINKED, walk.statusOf(root))
            assertEquals(HunkStatus.COVERED, walk.statusOf(a))
            assertEquals(HunkStatus.LINKED, walk.statusOf(test))
            assertEquals(1, updates.size)
            assertEquals(walk, updates.last())
        }

    @Test fun `invalid input is rejected without changing anything`() =
        runBlockingWithTimeout<Unit> {
            val unknown =
                assertThrows(ToolInputException::class.java) {
                    runBlockingWithTimeout { ledger.recordStep("t", "e", root, listOf(a, "src/Missing.kt#1"), emptyList(), emptyList()) }
                }
            assertTrue(unknown.message!!.contains("src/Missing.kt#1"))
            assertThrows(ToolInputException::class.java) {
                runBlockingWithTimeout {
                    ledger.recordStep("t", "e", root, listOf(a), listOf(WalkLink(a, "nope#9", WalkRelation.CAUSES, "r")), emptyList())
                }
            }
            // Covered hunks must be in the step, and the analyzed root cannot be covered.
            assertThrows(ToolInputException::class.java) {
                runBlockingWithTimeout { ledger.recordStep("t", "e", root, listOf(a), emptyList(), covered = listOf(b)) }
            }
            assertThrows(ToolInputException::class.java) {
                runBlockingWithTimeout { ledger.recordStep("t", "e", root, listOf(a), emptyList(), covered = listOf(root)) }
            }
            // A step's links must touch it; self-links and blank reasons are invalid.
            assertThrows(ToolInputException::class.java) {
                runBlockingWithTimeout {
                    ledger.recordStep(
                        "t",
                        "e",
                        root,
                        listOf(a),
                        listOf(WalkLink(b, test, WalkRelation.CAUSES, "r")),
                        emptyList(),
                    )
                }
            }
            assertThrows(ToolInputException::class.java) {
                runBlockingWithTimeout { ledger.addLinks(listOf(WalkLink(a, a, WalkRelation.RELATED, "r")), emit = true) }
            }
            assertThrows(ToolInputException::class.java) {
                runBlockingWithTimeout { ledger.addLinks(listOf(WalkLink(a, b, WalkRelation.RELATED, " ")), emit = true) }
            }
            assertEquals(0, ledger.stepCount)
            assertEquals(RenameFixture.hunkIds.size, ledger.pendingCount)
            assertTrue(updates.isEmpty())
        }

    @Test fun `links are deduplicated and status never drops`() =
        runBlockingWithTimeout<Unit> {
            ledger.recordStep("Call site", "A adapts.", a, emptyList(), emptyList(), emptyList())
            val change =
                ledger.recordStep(
                    "Rename",
                    "x",
                    root,
                    listOf(a, b),
                    listOf(
                        causes(a),
                        causes(a).copy(reason = "again"),
                        WalkLink(a, b, WalkRelation.SAME_EDIT, "same"),
                    ),
                    covered = listOf(a, b),
                )
            assertEquals(2, change.linksAdded)
            assertEquals(1, change.linksKnown)
            assertEquals(HunkStatus.LINKED, ledger.status(a)) // analyzed in S1, so not downgraded to covered
            assertEquals(HunkStatus.COVERED, ledger.status(b))
            val (added, known) =
                ledger.addLinks(
                    listOf(
                        WalkLink(b, a, WalkRelation.SAME_EDIT, "symmetric duplicate"),
                        WalkLink(b, test, WalkRelation.RELATED, "r"),
                    ),
                    emit = true,
                )
            assertEquals(1 to 1, added to known)
            assertEquals(listOf("S1", "S2"), ledger.snapshot().stepsOf(a).map { it.id })
        }

    @Test fun `extend step appends hunks and turns a standalone step into a chain`() =
        runBlockingWithTimeout<Unit> {
            val standalone = ledger.markStandalone(root, "Renames the loader.")
            assertEquals(WalkStepKind.STANDALONE, standalone.step.kind)
            assertEquals(HunkStatus.STANDALONE, ledger.status(root))
            assertThrows(ToolInputException::class.java) { runBlockingWithTimeout { ledger.markStandalone(root, "again") } }
            val extended =
                ledger.extendStep(
                    standalone.step.id,
                    listOf(a, b),
                    listOf(causes(a)),
                    covered = listOf(a, b),
                    explanation = "Sites follow.",
                )
            assertEquals(WalkStepKind.CHAIN, extended.step.kind)
            assertEquals(listOf(root, a, b), extended.step.hunks)
            assertTrue(extended.step.explanation.endsWith("Sites follow."))
            assertEquals(HunkStatus.LINKED, ledger.status(root))
            assertEquals(HunkStatus.COVERED, ledger.status(a))
            assertEquals(2, extended.newlyHandled)
            assertThrows(
                ToolInputException::class.java,
            ) { runBlockingWithTimeout { ledger.extendStep("S9", listOf(test), emptyList(), emptyList()) } }
            assertThrows(
                ToolInputException::class.java,
            ) { runBlockingWithTimeout { ledger.extendStep("S1", emptyList(), emptyList(), emptyList()) } }
        }

    @Test fun `finalize shows every pending hunk as unlinked and closes the ledger`() =
        runBlockingWithTimeout<Unit> {
            ledger.recordStep("Rename", "x", root, listOf(a), emptyList(), covered = listOf(a))
            val final = ledger.finalize()
            assertTrue(final.missingHunks().isEmpty())
            assertEquals(RenameFixture.hunkIds.toSet(), final.steps.flatMap { it.hunks }.toSet())
            assertEquals(5, final.coverage()[HunkStatus.UNLINKED])
            assertThrows(ToolInputException::class.java) { runBlockingWithTimeout { ledger.markStandalone(b, "late") } }
            ledger.setConfidence(mapOf())
            val done = ledger.markComplete()
            assertTrue(done.complete)
            assertEquals(done, updates.last())
        }

    @Test fun `steps keep one note per hunk, and extend_step adds or replaces them`() =
        runBlockingWithTimeout<Unit> {
            val recorded =
                ledger.recordStep(
                    "Rename",
                    "x",
                    root,
                    listOf(a, test),
                    listOf(causes(a)),
                    emptyList(),
                    notes = mapOf(" $root " to "Renames loadUser\n to fetchUser.", a to "Calls fetchUser."),
                )
            assertEquals(mapOf(root to "Renames loadUser to fetchUser.", a to "Calls fetchUser."), recorded.step.notes)
            assertThrows(ToolInputException::class.java) {
                runBlockingWithTimeout {
                    ledger.extendStep(
                        "S1",
                        emptyList(),
                        emptyList(),
                        emptyList(),
                        notes = mapOf(b to "Not in the step."),
                    )
                }
            }
            assertThrows(ToolInputException::class.java) {
                runBlockingWithTimeout { ledger.extendStep("S1", emptyList(), emptyList(), emptyList(), notes = mapOf(a to "  ")) }
            }
            val extended =
                ledger.extendStep(
                    "S1",
                    listOf(b),
                    emptyList(),
                    emptyList(),
                    notes =
                        mapOf(
                            a to "Passes the id.",
                            b to "Calls it too.",
                        ),
                )
            assertEquals(mapOf(root to "Renames loadUser to fetchUser.", a to "Passes the id.", b to "Calls it too."), extended.step.notes)
            val notesOnly = ledger.extendStep("S1", emptyList(), emptyList(), emptyList(), notes = mapOf(test to "Checks fetchUser."))
            assertEquals("Checks fetchUser.", notesOnly.step.noteOf(test))
            assertEquals("Checks fetchUser.", ledger.snapshot().step("S1")!!.noteOf(test))
        }

    @Test fun `a ledger of a built walkthrough keeps it and records nothing`() {
        val ledger = WalkLedger.of(WalkedFixture.finished)
        assertEquals(WalkedFixture.finished, ledger.snapshot())
        val error = runCatching { runBlockingWithTimeout { ledger.markStandalone(WalkedFixture.LOGO, "note") } }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("finished"))
    }
}
