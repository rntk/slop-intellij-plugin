package dev.insight.knowledge

import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.ControlFlowException
import dev.insight.llm.Completion
import dev.insight.llm.LlmToolCall
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DistillationWorkflowTest {
    @Test fun `organizer listener cancellation ends the run and keeps committed changes`() =
        runBlockingWithTimeout(timeoutMillis = 5_000) {
            val stop = CancellationException("Stopped by listener")
            val base = KnowledgeBase(InMemoryKnowledgeStore(), RatchetGuard(null))
            val failure =
                runCatching {
                    workflow(base).run(listOf("src"), KnowledgeProgress { _, _, _ -> }) { event ->
                        if (event is DistillEvent.Submitted) throw stop
                    }
                }.exceptionOrNull()
            assertTrue("Expected listener cancellation but got $failure", failure is CancellationException)
            assertEquals(stop.message, failure?.message)
            assertTrue(
                base
                    .entries()
                    .single()
                    .verdict.accepted,
            )
            assertEquals(1, base.snapshot().active().size)
        }

    @Test fun `IDE control flow from a listener escapes the worker tool call`() =
        runBlockingWithTimeout {
            val stop = object : RuntimeException(), ControlFlowException {}
            val base = KnowledgeBase(InMemoryKnowledgeStore(), RatchetGuard(null))
            val failure =
                runCatching {
                    workflow(base).run(listOf("src"), KnowledgeProgress { _, _, _ -> }) { event ->
                        if (event is DistillEvent.Proposed) throw stop
                    }
                }.exceptionOrNull()
            assertSame(stop, failure)
            assertTrue(base.entries().isEmpty())
        }

    private fun workflow(base: KnowledgeBase): DistillationWorkflow {
        var requests = 0
        val arguments =
            JsonParser
                .parseString(
                    """{"text":"The parser retains input order.","level":"file","anchors":[{"kind":"file","ref":"src/Parser.kt"}]}""",
                ).asJsonObject
        return DistillationWorkflow(
            base = base,
            partitioner = KnowledgePartitioner { listOf(KnowledgePartition("src", listOf("src/Parser.kt"), null)) },
            evidence = EvidenceProvider { _, _ -> emptyList() },
            resolver = AnchorResolver { AnchorState.Present("hash") },
            complete = {
                if (++requests == 1) {
                    Completion("", toolCalls = listOf(LlmToolCall("c1", DistillToolNames.PROPOSE_CLAIM, arguments)))
                } else {
                    Completion("Done")
                }
            },
            decide = null,
        )
    }
}
