package dev.insight.knowledge

import com.intellij.openapi.diagnostic.ControlFlowException
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ClaimClassifierTest {
    private val claim = Claim("c-1", "The parser retains the input order.", ClaimLevel.FILE, ClaimOrigin.GENERATED, "src", emptyList())

    @Test fun `draft reports a model failure and retries classification next time`() =
        runBlockingWithTimeout {
            var requests = 0
            val classifier =
                ClaimClassifier(decide = { request ->
                    if (++requests == 1) throw IOException("Decisions unavailable")
                    DecisionResponse(
                        "fake",
                        request.questions.mapValues { (_, question) ->
                            if (question is DecisionQuestion.Score) {
                                DecisionAnswer.Score(4.0, emptyMap(), emptyMap(), 1.0)
                            } else {
                                DecisionAnswer.Noul(0.0)
                            }
                        },
                        DecisionUsage(0, 0),
                    )
                })
            val renderer = KnowledgeDocRenderer(null, classifier)
            val state = KnowledgeState.EMPTY.apply(KnowledgeOp.Add(claim))
            val target = DocTarget("Parser", "src")

            val first = renderer.render(state, target)
            assertTrue(first.warnings.any { "heuristic" in it })
            assertEquals(listOf(claim.id), first.usedClaimIds)
            assertTrue(renderer.render(state, target).warnings.isEmpty())
            assertTrue(renderer.render(state, target).warnings.isEmpty())
            assertEquals(2, requests)
        }

    @Test fun `IDE control flow escapes classification`() =
        runBlockingWithTimeout {
            val stop = object : RuntimeException(), ControlFlowException {}
            val classifier = ClaimClassifier(decide = { throw stop })
            assertSame(stop, runCatching { classifier.classify(listOf(claim)) }.exceptionOrNull())
        }
}
