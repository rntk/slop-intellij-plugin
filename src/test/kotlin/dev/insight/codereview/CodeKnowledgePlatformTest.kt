package dev.insight.codereview

import com.intellij.openapi.components.service
import com.intellij.testFramework.FileEditorManagerTestCase
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionRequest
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.knowledge.Claim
import dev.insight.knowledge.ClaimLevel
import dev.insight.knowledge.ClaimOrigin
import dev.insight.knowledge.KnowledgeOp
import dev.insight.knowledge.KnowledgeService
import dev.insight.knowledge.accepted
import dev.insight.testing.runBlockingWithTimeout
import java.nio.file.Files
import java.nio.file.Path

@Suppress("ktlint:standard:function-naming")
class CodeKnowledgePlatformTest : FileEditorManagerTestCase() {
    private lateinit var knowledgeDir: Path
    private val service get() = project.service<KnowledgeService>()

    override fun setUp() {
        super.setUp()
        knowledgeDir = Files.createTempDirectory("knowledge-test")
        service.useDirectory(knowledgeDir.resolve("knowledge"))
        service.decisions = { null }
    }

    override fun tearDown() {
        try {
            service.stop()
            service.useDirectory(null)
            knowledgeDir.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    fun `test the loaded knowledge base uses the current Decisions configuration`() =
        runBlockingWithTimeout<Unit> {
            val first = FakeEntailment()
            val second = FakeEntailment { 0.1 }
            val base = service.base()
            val claim = Claim("c-1", "The widget doubles its input.", ClaimLevel.FILE, ClaimOrigin.GENERATED, "src/demo", emptyList())
            val rewrite = claim.copy(id = "c-2", text = "The widget multiplies the input by two.")
            base.submit(KnowledgeOp.Add(claim), "user")

            service.decisions = { first::decide }
            assertTrue(base.submit(KnowledgeOp.Rewrite(claim.id, rewrite), "organizer").verdict.accepted)

            service.decisions = { second::decide }
            val next = claim.copy(id = "c-3", text = "The widget triples its input.")
            assertFalse(base.submit(KnowledgeOp.Rewrite(rewrite.id, next), "organizer").verdict.accepted)
            assertEquals(1, first.requests.size)
            assertEquals(1, second.requests.size)
        }

    private class FakeEntailment(
        private val answer: (String) -> Double? = { 0.95 },
    ) {
        val requests = mutableListOf<DecisionRequest>()

        suspend fun decide(request: DecisionRequest): DecisionResponse {
            requests += request
            val answers =
                request.questions
                    .mapNotNull { (key, question) ->
                        if (question !is DecisionQuestion.Noul) null else answer(key)?.let { key to DecisionAnswer.Noul(it) }
                    }.toMap()
            return DecisionResponse("fake", answers, DecisionUsage(0, 0))
        }
    }
}
