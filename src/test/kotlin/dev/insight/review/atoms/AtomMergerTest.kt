package dev.insight.review.atoms

import dev.insight.decisions.DecisionRequest
import dev.insight.diff.walk.FakeDecisions
import dev.insight.diff.walk.noul
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

internal fun testAtom(
    name: String,
    first: Int,
    lines: Int = 5,
    path: String = "A.kt",
    trivial: Boolean = false,
) = ReviewAtom(
    id = "$path#$name",
    path = path,
    kind = AtomKind.DECLARATION,
    label = name,
    rows = first until first + lines,
    text = (0 until lines).joinToString("\n") { "$name line $it" },
    trivial = trivial,
)

class AtomMergerTest {
    private val atoms = listOf(testAtom("a", 1), testAtom("b", 10), testAtom("c", 20), testAtom("d", 30), testAtom("e", 1, path = "B.kt"))

    private fun ids(result: AtomMergeResult) = result.units.map { unit -> unit.atoms.joinToString("+") { it.label } }

    /** Approves pairs whose state names both [labels] in the asked pair. */
    private fun approving(vararg pairs: Pair<String, String>) =
        FakeDecisions { id, _, request ->
            val pair = pair(request, id)
            noul(if (pairs.any { it == pair }) 0.9 else 0.1)
        }

    private fun pair(
        request: DecisionRequest,
        ref: String,
    ): Pair<String, String> {
        val item =
            request.state.asJsonObject["pairs"]
                .asJsonArray
                .map { it.asJsonObject }
                .single { it["ref"].asString == ref }
        return item["first"].asJsonObject["label"].asString to item["second"].asJsonObject["label"].asString
    }

    @Test fun `merges only approved pairs, never across files`() =
        runBlockingWithTimeout {
            val fake = approving("a" to "b", "b" to "c")
            val result = AtomMerger(fake::decide).merge(atoms)
            assertEquals(listOf("a+b+c", "d", "e"), ids(result))
            assertEquals(1, fake.requests.size)
            assertEquals(
                3,
                fake.requests
                    .single()
                    .questions.size,
            )
            assertTrue(
                fake.requests
                    .single()
                    .questions.keys
                    .all { it.startsWith("merge_") },
            )
            assertEquals(listOf("A.kt#a", "A.kt#d", "B.kt#e"), result.units.map { it.id })
        }

    @Test fun `size cap stops a chain and pairs over the cap are not asked`() =
        runBlockingWithTimeout {
            val fake = approving("a" to "b", "b" to "c", "c" to "d")
            val result = AtomMerger(fake::decide, AtomMergeOptions(maxLines = 10)).merge(atoms)
            assertEquals(listOf("a+b", "c+d", "e"), ids(result))
            val capped = AtomMerger(fake::decide, AtomMergeOptions(maxLines = 9)).merge(atoms)
            assertEquals(listOf("a", "b", "c", "d", "e"), ids(capped))
            assertEquals(0, capped.requests)
        }

    @Test fun `requests are chunked by pair count`() =
        runBlockingWithTimeout {
            val fake = approving()
            val result = AtomMerger(fake::decide, AtomMergeOptions(pairsPerRequest = 2)).merge(atoms)
            assertEquals(2, fake.requests.size)
            assertEquals(2, result.requests)
        }

    @Test fun `requests run concurrently up to the limit and keep the request cap`() =
        runBlockingWithTimeout {
            val many = (0 until 9).map { testAtom("u$it", it * 10 + 1) }
            val fake = approving("u0" to "u1", "u6" to "u7")
            var inFlight = 0
            var peak = 0
            val progress = mutableListOf<Int>()

            suspend fun run(options: AtomMergeOptions) =
                AtomMerger({ request ->
                    peak = maxOf(peak, ++inFlight)
                    kotlinx.coroutines.yield()
                    inFlight--
                    fake.decide(request)
                }, options).merge(many) { done, _ -> progress += done }

            val result = run(AtomMergeOptions(pairsPerRequest = 2, concurrency = 3))
            assertEquals(3, peak)
            assertEquals(4, result.requests)
            assertEquals(listOf("u0+u1", "u2", "u3", "u4", "u5", "u6+u7", "u8"), ids(result))
            assertEquals(progress.sorted(), progress)
            assertEquals(8, progress.last())

            val capped = run(AtomMergeOptions(pairsPerRequest = 2, concurrency = 3, maxRequests = 2))
            assertEquals(2, capped.requests)
            assertTrue(capped.warnings.single().contains("4 atom pairs"))
        }

    @Test fun `tiny and trivial atoms join a neighbour without asking`() =
        runBlockingWithTimeout {
            val list = listOf(testAtom("imports", 1, 3, trivial = true), testAtom("a", 5), testAtom("get", 11, 1), testAtom("tail", 13, 3))
            val result = AtomMerger(null).merge(list)
            assertEquals(listOf("imports+a", "get+tail"), ids(result))
        }

    @Test fun `without decisions or on failure atoms stay separate`() =
        runBlockingWithTimeout {
            assertEquals(listOf("a", "b", "c", "d", "e"), ids(AtomMerger(null).merge(atoms)))
            val failing = AtomMerger({ throw IOException("down") }).merge(atoms)
            assertEquals(listOf("a", "b", "c", "d", "e"), ids(failing))
            assertEquals(1, failing.warnings.size)
            assertTrue(failing.warnings.single().contains("down"))
        }

    @Test fun `context limit splits the request`() =
        runBlockingWithTimeout {
            val sizes = mutableListOf<Int>()
            val fake = approving("a" to "b")
            val result =
                AtomMerger({ request ->
                    sizes += request.questions.size
                    if (request.questions.size > 1) throw dev.insight.llm.LlmContextLimitException("too big")
                    fake.decide(request)
                }).merge(atoms)
            assertEquals(listOf(3, 2, 1, 1, 1), sizes)
            assertEquals(listOf("a+b", "c", "d", "e"), ids(result))
        }

    @Test fun `merge request estimator accounts for tiny grouping, size caps, batching and maxRequests`() {
        assertEquals(0, estimateAtomMergeRequests(emptyList()))
        assertEquals(0, estimateAtomMergeRequests(atoms, AtomMergeOptions(maxRequests = 0)))
        assertEquals(0, estimateAtomMergeRequests(atoms, AtomMergeOptions(maxLines = 9)))
        assertEquals(1, estimateAtomMergeRequests(atoms))
        assertEquals(2, estimateAtomMergeRequests(atoms, AtomMergeOptions(pairsPerRequest = 2)))

        val withTiny = listOf(testAtom("imports", 1, 3, trivial = true), testAtom("a", 5), testAtom("b", 12))
        // imports joins a deterministically, leaving one mergeable pair (imports+a, b).
        assertEquals(1, estimateAtomMergeRequests(withTiny, AtomMergeOptions(pairsPerRequest = 1)))

        val manySmall = (0 until 10).map { testAtom("u$it", it * 10 + 1) }
        // 9 pairs batched at 2 per request = 5 requests, capped by maxRequests = 3.
        assertEquals(3, estimateAtomMergeRequests(manySmall, AtomMergeOptions(pairsPerRequest = 2, maxRequests = 3)))
        // Character budget forces smaller batches.
        assertEquals(9, estimateAtomMergeRequests(manySmall, AtomMergeOptions(stateChars = 1)))

        val options = AtomOptions(merge = AtomMergeOptions(pairsPerRequest = 2), summary = AtomSummaryOptions(unitsPerRequest = 10))
        // 2 merge requests + 1 summary request = 3 with decisions vs 1 without.
        assertEquals(3, estimateAtomRunRequests(atoms, withDecisions = true, options = options))
        assertEquals(1, estimateAtomRunRequests(atoms, withDecisions = false, options = options))
    }

    @Test fun `diff hunk pairs use diff question and code pairs use code question`() =
        runBlockingWithTimeout {
            val hunks =
                listOf(
                    ReviewAtom("A.kt#1", "A.kt", AtomKind.HUNK, "Hunk 1", 1..5, (0 until 5).joinToString("\n") { "+h1 $it" }),
                    ReviewAtom("A.kt#2", "A.kt", AtomKind.HUNK, "Hunk 2", 10..14, (0 until 5).joinToString("\n") { "+h2 $it" }),
                    testAtom("fn1", 1, path = "B.kt"),
                    testAtom("fn2", 10, path = "B.kt"),
                )
            val fake = approving()
            AtomMerger(fake::decide).merge(hunks)
            val questions = fake.requests.single().questions
            assertEquals(2, questions.size)
            assertTrue(
                questions
                    .getValue("merge_1")
                    .instructions.asString
                    .contains("neighbouring diff hunks"),
            )
            assertTrue(
                questions
                    .getValue("merge_2")
                    .instructions.asString
                    .contains("neighbouring pieces of code"),
            )
        }
}
