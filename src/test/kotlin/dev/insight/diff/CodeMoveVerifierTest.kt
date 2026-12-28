package dev.insight.diff

import com.google.gson.JsonObject
import dev.insight.callgraph.LineChange
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionApiException
import dev.insight.decisions.DecisionBackend
import dev.insight.decisions.DecisionContextLimitException
import dev.insight.decisions.DecisionLimits
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionRequest
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.model.ReviewFile
import dev.insight.prompts.Prompts
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeMoveVerifierTest {
    // A wrapper panel deleted from a card, and an unrelated one written elsewhere, which the textual matcher pairs.
    private val cardBefore =
        """
        |section(
        |    "Summary",
        |    JPanel(StackLayout { scaled(2) }).apply {
        |        isOpaque = false
        |        add(summaryText)
        |        add(summaryStatus)
        |        add(
        |            JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
        |                isOpaque = false
        |                add(summaryRetry)
        |            },
        |        )
        |    },
        |)
        |
        """.trimMargin()
    private val cardAfter =
        """
        |section(
        |    "Summary",
        |    JPanel(StackLayout { scaled(4) }).apply {
        |        isOpaque = false
        |        add(summaryText)
        |        add(summaryStatus)
        |    },
        |).apply {
        |    addTrailingToHeader(summaryRetry)
        |}
        |
        """.trimMargin()
    private val matchBefore =
        """
        |header.apply {
        |    add(toolbar, BorderLayout.WEST)
        |    add(statusLabel, BorderLayout.CENTER)
        |}
        |
        """.trimMargin()
    private val matchAfter =
        """
        |header.apply {
        |    add(toolbar, BorderLayout.WEST)
        |    add(
        |        JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        |            isOpaque = false
        |            add(scopeNoticeLabel, BorderLayout.WEST)
        |            add(statusLabel, BorderLayout.CENTER)
        |        },
        |        BorderLayout.CENTER,
        |    )
        |}
        |
        """.trimMargin()

    private fun file(
        path: String,
        before: String,
        after: String,
        changes: List<LineChange>,
    ) = ReviewFile(path, "/$path", null, "modified", reviewPatch(before, after, changes), path, before, after)

    private val card = file("CanvasCardView.kt", cardBefore, cardAfter, listOf(LineChange(2, 3, 2, 3), LineChange(6, 14, 6, 10)))
    private val match = file("CodeMatchView.kt", matchBefore, matchAfter, listOf(LineChange(2, 3, 2, 10)))

    private val limits = DecisionLimits.of(DecisionBackend.SYSTEM_ONE)

    private fun answering(
        vararg answers: DecisionAnswer?,
        requests: MutableList<DecisionRequest> = mutableListOf(),
    ): suspend (DecisionRequest) -> DecisionResponse =
        { request ->
            requests += request
            DecisionResponse(
                "jev",
                request.questions.keys
                    .zip(answers.toList())
                    .mapNotNull { (key, answer) -> answer?.let { key to it } }
                    .toMap(),
                DecisionUsage(1, 1),
            )
        }

    @Test
    fun `each block is asked about with its context on both sides`() =
        runBlocking {
            val block = codeMoves(listOf(card, match)).blocks.single()
            val requests = mutableListOf<DecisionRequest>()
            val verdicts =
                CodeMoveVerifier(
                    answering(DecisionAnswer.Noul(0.1, 0.9), requests = requests),
                    limits,
                    Prompts.BUNDLED,
                ).verify(card, match, listOf(block)).verdicts

            assertEquals(mapOf(block to MoveVerdict(0.1, 0.9)), verdicts)
            val request = requests.single()
            val state = request.state as JsonObject
            assertEquals("CanvasCardView.kt", state["from"].asString)
            assertEquals("CodeMatchView.kt", state["to"].asString)
            val question = request.questions.getValue("block_1") as DecisionQuestion.Noul
            val instructions = question.instructions as JsonObject
            val removed = instructions.getAsJsonObject("removed")["code"].asString
            val added = instructions.getAsJsonObject("added")["code"].asString
            // The context tells a deleted wrapper from a relocated one: the retry link went to the header, not to the other file.
            assertTrue(removed, removed.contains("add(summaryRetry)"))
            assertTrue(removed, removed.contains("> " + "        add("))
            assertTrue(added, added.contains("scopeNoticeLabel"))
            assertTrue(added, added.contains("> " + "            isOpaque = false"))
            assertFalse(added, added.contains("> " + "            add(scopeNoticeLabel"))
        }

    @Test
    fun `blocks are asked in batches and unanswered ones have no verdict`() =
        runBlocking {
            val blocks = (1..3).map { MovedBlock("CanvasCardView.kt", "CodeMatchView.kt", it..it, it..it, 1) }
            val requests = mutableListOf<DecisionRequest>()
            val check =
                CodeMoveVerifier(answering(DecisionAnswer.Noul(0.9), null, requests = requests), limits, Prompts.BUNDLED, batchSize = 2)
                    .verify(card, match, blocks)

            assertEquals(listOf(2, 1), requests.map { it.questions.size })
            assertEquals(listOf(blocks[0], blocks[2]), check.verdicts.keys.toList())
            assertEquals(
                "2 of 3 blocks likely moved · 1 unanswered",
                moveCheckSummary(check),
            )
        }

    @Test
    fun `requests keep to the backend's limits and skip only individually oversized blocks`() =
        runBlocking {
            // About 25k estimated tokens each: one fits System One's question limit, three don't fit its request limit.
            val lines = MutableList(40) { "context" }
            for (line in listOf(0, 10, 30)) lines[line] = "x".repeat(50_000)
            lines[20] = "x".repeat(70_000)
            val source = card.copy(before = lines.joinToString("\n"))
            val blocks = listOf(1, 11, 21, 31).map { MovedBlock(card.path, match.path, it..it, 1..1, 1) }
            val requests = mutableListOf<DecisionRequest>()
            val answer = DecisionAnswer.Noul(0.9)
            val decide = answering(answer, answer, answer, answer, requests = requests)
            val check = CodeMoveVerifier(decide, limits, Prompts.BUNDLED).verify(source, match, blocks)

            assertEquals(listOf(2, 1), requests.map { it.questions.size })
            assertEquals(listOf(blocks[0], blocks[1], blocks[3]), check.verdicts.keys.toList())
            assertEquals(listOf(blocks[2]), check.oversized)
            assertEquals("3 of 4 blocks likely moved · 1 too large", moveCheckSummary(check))
            assertTrue(moveCheckTooltip(check).contains("21–21 → 1–1: Too large to verify"))

            requests.clear()
            assertEquals(
                "Too large to verify",
                moveCheckSummary(CodeMoveVerifier(decide, limits, Prompts.BUNDLED).verify(source, match, listOf(blocks[2]))),
            )
            assertTrue(requests.isEmpty())

            val google = DecisionLimits.of(DecisionBackend.GEMINI_DECISION_2)
            assertTrue(CodeMoveVerifier(decide, google, Prompts.BUNDLED).verify(source, match, blocks).oversized.isEmpty())
            assertEquals(listOf(4), requests.map { it.questions.size })
        }

    @Test
    fun `a batch the server finds too large is halved and other failures are not hidden`() =
        runBlocking {
            val blocks = (1..4).map { MovedBlock("CanvasCardView.kt", "CodeMatchView.kt", it..it, it..it, 1) }
            val sizes = mutableListOf<Int>()
            val rejections =
                listOf(
                    DecisionContextLimitException("too large"),
                    DecisionApiException(413, "", null),
                    DecisionApiException(400, """{"detail":"Request is too large"}""", null),
                )
            for (rejection in rejections) {
                sizes.clear()
                val check =
                    CodeMoveVerifier({ request ->
                        sizes += request.questions.size
                        val last = "\"lines\":\"4–4\"" in request.questions.values.joinToString { it.instructions.toString() }
                        if (request.questions.size > 2 || last) throw rejection
                        answering(DecisionAnswer.Noul(0.9), DecisionAnswer.Noul(0.9))(request)
                    }, limits, Prompts.BUNDLED).verify(card, match, blocks)
                assertEquals(listOf(4, 2, 2, 1, 1), sizes)
                assertEquals(blocks.take(3), check.verdicts.keys.toList())
                assertEquals(blocks.drop(3), check.oversized)
            }
            val unknownModel = DecisionApiException(400, """{"detail":"Unknown model"}""", null)
            val invalid = CodeMoveVerifier({ throw unknownModel }, limits, Prompts.BUNDLED)
            assertThrows(DecisionApiException::class.java) { runBlocking { invalid.verify(card, match, blocks) } }
            Unit
        }

    @Test
    fun `limits follow the backend and the configured window`() {
        assertEquals(DecisionLimits(64_000, 32_000), DecisionLimits.of(DecisionBackend.SYSTEM_ONE))
        assertEquals(DecisionLimits(262_144, 262_144), DecisionLimits.of(DecisionBackend.GEMINI_DECISION_1))
        assertEquals(DecisionLimits(40_000, 32_000), DecisionLimits.of(DecisionBackend.SYSTEM_ONE, 40_000))
        assertEquals(DecisionLimits(8_000, 8_000), DecisionLimits.of(DecisionBackend.SYSTEM_ONE, 8_000))
        assertEquals(DecisionLimits(262_144, 262_144), DecisionLimits.of(DecisionBackend.SYSTEM_ONE, 262_144))
    }

    @Test
    fun `tooltip describes each block and includes confidence only when available`() {
        val first = MovedBlock("a", "b", 1..3, 4..6, 3)
        val second = MovedBlock("a", "b", 10..11, 20..21, 2)
        val check = MoveCheck.Done(mapOf(first to MoveVerdict(0.87, 0.95), second to MoveVerdict(0.12, null)), 2)
        assertEquals(
            "<html>Decisions API verification" +
                "<br>3 lines · 1–3 → 4–6: Likely moved · 87%, confidence 95%" +
                "<br>2 lines · 10–11 → 20–21: Likely not a move · 12%</html>",
            moveCheckTooltip(check),
        )
    }

    @Test
    fun `summaries name the verdict of one block or count several`() {
        val block = MovedBlock("a", "b", 1..3, 1..3, 3)
        assertEquals("Likely moved · 87%", moveCheckSummary(MoveCheck.Done(mapOf(block to MoveVerdict(0.87, null)), 1)))
        assertEquals("Likely not a move · 12%", moveCheckSummary(MoveCheck.Done(mapOf(block to MoveVerdict(0.12, null)), 1)))
        assertEquals("No answer", moveCheckSummary(MoveCheck.Done(emptyMap(), 1)))
    }

    @Test
    fun `block summary reports verdict, oversized, or no answer`() {
        val moved = MovedBlock("a", "b", 1..3, 1..3, 3)
        val rejected = MovedBlock("a", "b", 5..7, 5..7, 3)
        val oversized = MovedBlock("a", "b", 10..12, 10..12, 3)
        val unanswered = MovedBlock("a", "b", 15..17, 15..17, 3)
        val check =
            MoveCheck.Done(
                verdicts = mapOf(moved to MoveVerdict(0.87, null), rejected to MoveVerdict(0.12, null)),
                blocks = 4,
                oversized = listOf(oversized),
            )
        assertEquals("Likely moved · 87%", moveBlockSummary(check, moved))
        assertEquals("Likely not a move · 12%", moveBlockSummary(check, rejected))
        assertEquals("Too large to verify", moveBlockSummary(check, oversized))
        assertEquals("No answer", moveBlockSummary(check, unanswered))
    }

    @Test
    fun `evidence omits distant unchanged lines and marks only matches across hunks`() {
        val first = "val first = prepareOriginalPayload()"
        val second = "val second = calculateFinalResult()"
        val sourcePatch = "@@ -2 +1,0 @@\n-$first\n@@ -20 +18,0 @@\n-$second"
        val targetPatch = "@@ -3,0 +4 @@\n+$first\n@@ -26,0 +28 @@\n+$second"
        val sourceText =
            (1..22).joinToString("\n") {
                when (it) {
                    2 -> first
                    20 -> second
                    else -> "source context $it"
                }
            }
        val targetText =
            (1..30).joinToString("\n") {
                when (it) {
                    4 -> first
                    28 -> second
                    else -> "target context $it"
                }
            }
        val source = ReviewFile("source.kt", "/source.kt", null, "modified", sourcePatch, "source", before = sourceText)
        val target = ReviewFile("target.kt", "/target.kt", null, "modified", targetPatch, "target", after = targetText)

        val block = codeMoves(listOf(source, target), minLines = 2).blocks.single()
        val instructions = CodeMoveRequest(source, target, Prompts.BUNDLED).question(block).instructions as JsonObject
        val removed = instructions.getAsJsonObject("removed")["code"].asString
        val added = instructions.getAsJsonObject("added")["code"].asString

        assertEquals(listOf("2 | > $first", "20 | > $second"), removed.lines().filter { " | > " in it })
        assertEquals(listOf("4 | > $first", "28 | > $second"), added.lines().filter { " | > " in it })
        assertTrue(removed, "3 |   source context 3" in removed)
        assertTrue(added, "27 |   target context 27" in added)
        assertFalse(removed, "source context 10" in removed)
        assertFalse(added, "target context 10" in added)
    }
}
