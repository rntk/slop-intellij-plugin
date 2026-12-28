package dev.insight.review.atoms

import dev.insight.diff.walk.FakeDecisions
import dev.insight.diff.walk.noul
import dev.insight.prompts.Prompts
import dev.insight.review.Summary
import dev.insight.review.SummarySource.Rows
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AtomSummaryWorkflowTest {
    @Test fun `run sequences merge, planned units, previous reuse, batch saves, and progress phases`() =
        runBlockingWithTimeout {
            val plannedUnit = AtomUnit.of(listOf(testAtom("planned", 1, path = "P.kt")))
            val reusedUnit = AtomUnit.of(listOf(testAtom("keep", 1, path = "A.kt")))
            val mergeLeft = testAtom("m1", 10, path = "A.kt")
            val mergeRight = testAtom("m2", 20, path = "A.kt")
            val separate = testAtom("sep", 30, path = "A.kt")

            val fakeDecisions =
                FakeDecisions { id, _, request ->
                    noul(if (pairLabels(request, id) == ("m1" to "m2")) 0.9 else 0.1)
                }

            val previous =
                AtomSummaries(
                    listOf(plannedUnit, reusedUnit),
                    mapOf(reusedUnit.id to Summary.plain("Kept summary.")),
                )

            val events = mutableListOf<String>()
            val savedSnapshots = mutableListOf<AtomSummaries>()
            val options =
                AtomOptions(
                    summary = AtomSummaryOptions(unitsPerRequest = 1, concurrency = 1, attempts = 1),
                )

            val result =
                AtomSummaryWorkflow(
                    complete = { request ->
                        events += "complete"
                        citeFirstRow(request)
                    },
                    decide = fakeDecisions::decide,
                    prompts = Prompts.BUNDLED,
                    options = options,
                ).run(
                    atoms = listOf(reusedUnit.atoms.single(), mergeLeft, mergeRight, separate),
                    previous = previous,
                    onProgress = { phase, done, total -> events += "progress:$phase:$done/$total" },
                    save = { snapshot ->
                        savedSnapshots += snapshot
                        events += "save:${snapshot.count}/${snapshot.units.size}"
                    },
                    planned = listOf(plannedUnit),
                )

            assertNull(result.error)
            assertEquals(emptyList<String>(), result.warnings)
            assertEquals(1, result.decisionRequests)
            assertEquals(3, result.completionRequests)

            val mergedUnit = AtomUnit.of(listOf(mergeLeft, mergeRight))
            val expectedUnits = listOf(plannedUnit, reusedUnit, mergedUnit, AtomUnit.of(listOf(separate)))
            assertEquals(expectedUnits, result.document.summaries.units)
            assertTrue(result.document.summaries.complete)
            assertEquals(
                "Kept summary.",
                result.document.summaries
                    .summary(reusedUnit.id)
                    ?.text,
            )

            // Save is called first with the merge plan + reused summary before any completion executes,
            // then once after each accepted 1-unit batch.
            assertEquals(listOf(1, 2, 3, 4), savedSnapshots.map { it.count })
            assertEquals(expectedUnits, savedSnapshots.first().units)
            assertTrue(events.indexOf("save:1/4") < events.indexOf("complete"))

            val mergeProgressIndex = events.indexOfFirst { it.startsWith("progress:MERGE:") }
            val summarizeProgress = events.filter { it.startsWith("progress:SUMMARIZE:") }
            assertTrue(mergeProgressIndex >= 0)
            assertTrue(mergeProgressIndex < events.indexOf("save:1/4"))
            assertEquals(
                listOf(
                    "progress:SUMMARIZE:1/4",
                    "progress:SUMMARIZE:2/4",
                    "progress:SUMMARIZE:3/4",
                    "progress:SUMMARIZE:4/4",
                ),
                summarizeProgress,
            )
        }

    @Test fun `run saves once and skips completions when previous covers every merged unit`() =
        runBlockingWithTimeout {
            val a = testAtom("a", 1, path = "A.kt")
            val b = testAtom("b", 10, path = "A.kt")
            val unitA = AtomUnit.of(listOf(a))
            val unitB = AtomUnit.of(listOf(b))
            val previous =
                AtomSummaries(
                    listOf(unitA, unitB),
                    mapOf(
                        unitA.id to Summary.plain("A."),
                        unitB.id to Summary.plain("B."),
                    ),
                )

            val saves = mutableListOf<AtomSummaries>()
            val result =
                AtomSummaryWorkflow(
                    complete = { error("No completion expected when all units are reused") },
                    decide = null,
                    prompts = Prompts.BUNDLED,
                ).run(listOf(a, b), previous = previous, save = { saves += it })

            assertEquals(0, result.decisionRequests)
            assertEquals(0, result.completionRequests)
            assertNull(result.error)
            assertEquals(1, saves.size)
            assertTrue(result.document.summaries.complete)
        }

    @Test fun `summarize retains previous matches, saves succeeded batches, and propagates error and warnings`() =
        runBlockingWithTimeout {
            val reused = AtomUnit.of(listOf(testAtom("r", 1, path = "A.kt")))
            val succeeds = AtomUnit.of(listOf(testAtom("ok", 10, path = "A.kt")))
            val fails = AtomUnit.of(listOf(testAtom("bad", 20, path = "A.kt")))
            val units = listOf(reused, succeeds, fails)
            val previous = AtomSummaries(listOf(reused), mapOf(reused.id to Summary.plain("Reused.")))

            val saves = mutableListOf<AtomSummaries>()
            val progress = mutableListOf<Pair<Int, Int>>()
            var calls = 0
            val options = AtomOptions(summary = AtomSummaryOptions(unitsPerRequest = 1, concurrency = 1, attempts = 1))

            val result =
                AtomSummaryWorkflow(
                    complete = { request ->
                        calls++
                        if (calls == 1) citeFirstRow(request) else throw IOException("network down")
                    },
                    decide = null,
                    prompts = Prompts.BUNDLED,
                    options = options,
                ).summarize(
                    units = units,
                    previous = previous,
                    onProgress = { phase, done, total ->
                        assertEquals(AtomPhase.SUMMARIZE, phase)
                        progress += done to total
                    },
                    save = { saves += it },
                )

            assertEquals(0, result.decisionRequests)
            assertEquals(emptyList<String>(), result.warnings)
            assertNotNull(result.error)
            assertTrue(result.error!!.contains("network down"))
            assertFalse(result.document.summaries.complete)
            assertEquals(listOf(fails), result.document.summaries.missing())
            assertEquals(
                "Reused.",
                result.document.summaries
                    .summary(reused.id)
                    ?.text,
            )
            assertNotNull(result.document.summaries.summary(succeeds.id))
            assertNull(result.document.summaries.summary(fails.id))

            assertEquals(listOf(1, 2), saves.map { it.count })
            assertEquals(listOf(1 to 3, 2 to 3), progress)
        }

    @Test fun `run reuses unchanged summaries and writes the rest`() =
        runBlockingWithTimeout {
            val atoms = listOf(testAtom("a", 1), testAtom("b", 10))
            val first = AtomSummaryWorkflow(::citeFirstRow, null, Prompts.BUNDLED).run(atoms)
            assertTrue(first.document.summaries.complete)

            val shifted = listOf(testAtom("a", 3), testAtom("b2", 12))
            var calls = 0
            val saves = mutableListOf<Int>()
            val second =
                AtomSummaryWorkflow({
                    calls++
                    citeFirstRow(it)
                }, null, Prompts.BUNDLED).run(shifted, first.document.summaries, save = { saves += it.count })
            assertEquals(1, calls)
            assertEquals(listOf(1, 2), saves)
            val document = second.document
            assertEquals(
                listOf(Rows(3, 3)),
                document.summaries
                    .summary("A.kt#a")!!
                    .segments
                    .single()
                    .sources,
            )
            assertEquals(
                listOf(Rows(12, 12)),
                document.summaries
                    .summary("A.kt#b2")!!
                    .segments
                    .single()
                    .sources,
            )
            assertEquals(listOf("A.kt#a", "A.kt#b2"), document.file("A.kt")!!.entries.map { it.unit.id })
        }
}
