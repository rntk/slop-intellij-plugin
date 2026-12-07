package dev.insight.knowledge

import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.llm.Completion
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DriftCheckWorkflowTest {
    private val base = KnowledgeBase(InMemoryKnowledgeStore(), RatchetGuard(null))
    private val progress = KnowledgeProgress { _, _, _ -> }
    private val path = "flows/import.md"
    private val importer = Anchor(AnchorKind.FILE, "src/Importer.kt")

    @Test fun `confirms once, skips unchanged code, and verifies a moved anchor`() =
        runBlockingWithTimeout {
            val doc = DocInput(path, "The importer validates its input.")
            val moved = importer.copy(ref = "src/imports/Importer.kt", fingerprint = "v2")
            var movedFile = false
            val evidenceAnchors = mutableListOf<Anchor>()
            val workflow =
                DriftCheckWorkflow(
                    base = base,
                    anchorer = ClaimAnchorer { _, _ -> listOf(importer) },
                    resolver =
                        AnchorResolver { anchor ->
                            when {
                                !movedFile -> AnchorState.Present("v1")
                                anchor.ref == importer.ref -> AnchorState.Moved(moved.ref, moved.fingerprint)
                                else -> AnchorState.Present(moved.fingerprint)
                            }
                        },
                    evidence =
                        EvidenceProvider { anchors, _ ->
                            val anchor = anchors.single()
                            evidenceAnchors += anchor
                            listOf(Evidence(anchor.ref, "validate(input)"))
                        },
                    decide = { verdict(0.9) },
                    complete = null,
                )

            val first = workflow.check(listOf(doc), progress)
            val id = first.findings.single().claimId
            assertEquals(DriftKind.OK, first.findings.single().kind)
            assertEquals(1, first.counts.added)
            assertEquals(listOf(importer.copy(fingerprint = "v1")), base.snapshot()[id]?.anchors)

            val next = workflow.check(listOf(doc), progress)
            assertEquals(1, next.counts.unchanged)
            assertEquals(0, next.counts.verified)
            assertEquals(emptyList<DriftFinding>(), next.findings)

            movedFile = true
            val afterMove = workflow.check(listOf(doc), progress)
            assertEquals(id, afterMove.findings.single().claimId)
            assertEquals(DriftKind.OK, afterMove.findings.single().kind)
            assertEquals(1, afterMove.counts.reanchored)
            assertEquals(1, afterMove.counts.verified)
            assertEquals(listOf(moved), base.snapshot()[id]?.anchors)
            assertEquals(listOf(importer.copy(fingerprint = "v1"), moved), evidenceAnchors)
            assertEquals(2, base.entries().count { it.op is KnowledgeOp.Confirm && it.verdict.accepted })
        }

    @Test fun `suggests only valid edits for stale or broken statements and keeps the original claim text`() =
        runBlockingWithTimeout {
            val stale = "The importer accepts CSV."
            val broken = "The legacy reader loads records."
            val detailed = "The importer uses a buffer of 512 bytes."
            val doc = DocInput(path, "# Import\n$stale\n$broken\n$detailed")
            val legacy = Anchor(AnchorKind.FILE, "src/LegacyReader.kt")
            val findings = mutableListOf<DriftFinding>()
            val workflow =
                DriftCheckWorkflow(
                    base = base,
                    anchorer = ClaimAnchorer { text, _ -> listOf(if (text == broken) legacy else importer) },
                    resolver = AnchorResolver { if (it == legacy) AnchorState.Gone else AnchorState.Present("v1") },
                    evidence = EvidenceProvider { anchors, _ -> listOf(Evidence(anchors.single().ref, "readJson()")) },
                    decide = { request ->
                        when (
                            request.state.asJsonObject
                                .get("statement")
                                .asString
                        ) {
                            stale -> verdict(0.2)
                            detailed -> verdict(0.95, DETAIL_VOLATILE)
                            else -> error("Unexpected statement sent for verification")
                        }
                    },
                    complete = { request ->
                        val prompt = request.messages.last().content
                        assertTrue(prompt.contains("Flagged statements:"))
                        assertTrue(prompt.contains("evidence: ${importer.ref}: readJson()"))
                        Completion(
                            """
                            {"patches":[
                              {"start_line":2,"end_line":2,"old":"$stale","new":"The importer accepts JSON.","reason":"Format changed"},
                              {"start_line":3,"end_line":3,"old":"$broken","new":"","reason":"Reader removed"},
                              {"start_line":4,"end_line":4,"old":"$detailed","new":"The importer buffers input."},
                              {"start_line":2,"end_line":2,"old":"This text is absent.","new":"Replacement."}
                            ]}
                            """.trimIndent(),
                        )
                    },
                )

            val report = workflow.check(listOf(doc), progress) { findings += it }
            assertEquals(
                listOf(DriftKind.STALE, DriftKind.BROKEN_ANCHOR, DriftKind.TOO_DETAILED),
                report.findings.map { it.kind },
            )
            assertEquals(listOf(2, 3, 4), report.issues.map { it.startLine })
            assertEquals(report.findings, findings.sortedBy { it.startLine })
            assertEquals(2, report.counts.verified)
            assertEquals(
                listOf(
                    DocPatch(path, 2, 2, stale, "The importer accepts JSON.", "Format changed"),
                    DocPatch(path, 3, 3, broken, "", "Reader removed"),
                ),
                report.patches,
            )
            assertTrue(report.warnings.single().contains("Dropped 2 suggested edits"))
            assertTrue(report.toMarkdown().contains("$path:2"))
            assertTrue(report.toMarkdown().contains("New: (remove)"))
            val byText = base.snapshot().active().associateBy { it.text }
            assertEquals(setOf(stale, broken, detailed), byText.keys)
            assertTrue(byText.getValue(stale).status is ClaimStatus.Suspect)
            assertTrue(byText.getValue(broken).status is ClaimStatus.Suspect)
            assertEquals(ClaimStatus.Live, byText.getValue(detailed).status)
        }

    @Test fun `sync retires a removed sentence and can track it again when it returns`() =
        runBlockingWithTimeout {
            val doc = DocInput(path, "## Entry points\n- [Import](../src/Importer.kt) validates input.")
            val workflow =
                DriftCheckWorkflow(
                    base = base,
                    anchorer = ClaimAnchorer { _, _ -> emptyList() },
                    resolver = AnchorResolver { error("No anchor to resolve") },
                    evidence = EvidenceProvider { _, _ -> error("No anchor to read") },
                    decide = null,
                    complete = null,
                )

            val first = workflow.check(listOf(doc), progress)
            val id = first.findings.single().claimId
            val original = requireNotNull(base.snapshot()[id])
            assertEquals(DriftKind.UNANCHORED, first.findings.single().kind)
            assertEquals(ClaimOrigin.HUMAN, original.origin)
            assertEquals("import", original.area)
            assertEquals(listOf(Citation(path, 2, 2)), original.citations)
            assertEquals(setOf(DriftCheckWorkflow.TAG_DOC, DriftCheckWorkflow.TAG_ENTRY_POINT), original.tags)
            assertEquals(0, workflow.check(listOf(doc), progress).counts.added)

            val removed = workflow.check(listOf(doc.copy(text = "## Entry points")), progress)
            assertEquals(1, removed.counts.retired)
            assertEquals(0, removed.counts.claims)
            val retirement = base.snapshot()[id]?.status as ClaimStatus.Retired
            assertEquals(RetireEvidence.ByUser("removed from $path"), retirement.evidence)
            assertEquals(RatchetGuard.USER, base.entries().last().actor)

            val restored = workflow.check(listOf(doc), progress)
            assertEquals(1, restored.counts.added)
            val active = base.snapshot().active().single()
            assertNotEquals(id, active.id)
            assertEquals(original.text, active.text)
            assertTrue(restored.warnings.single().contains("only anchors were checked"))
        }

    @Test fun `reports missing evidence and enforces the shared evidence budget`() =
        runBlockingWithTimeout {
            val doc = DocInput(path, "The importer loads input. The importer validates input. The importer records the result.")
            val budgets = mutableListOf<Int>()
            var decisions = 0
            val workflow =
                DriftCheckWorkflow(
                    base = base,
                    anchorer = ClaimAnchorer { _, _ -> listOf(importer) },
                    resolver = AnchorResolver { AnchorState.Present("v1") },
                    evidence =
                        EvidenceProvider { _, budget ->
                            budgets += budget
                            if (budgets.size == 1) emptyList() else listOf(Evidence(importer.ref, "code"))
                        },
                    decide = {
                        decisions++
                        verdict(0.9)
                    },
                    complete = null,
                    limits = DriftLimits(parallelism = 1, evidenceCharsPerClaim = 8, maxEvidenceChars = 4),
                )
            val report = workflow.check(listOf(doc), progress)
            assertEquals(listOf(4, 4), budgets)
            assertEquals(1, decisions)
            assertEquals(1, report.counts.verified)
            assertEquals(2, report.counts.skipped)
            assertEquals(listOf(DriftKind.OK), report.findings.map { it.kind })
            assertEquals(2, report.warnings.size)
            assertTrue(report.warnings.any { it.contains("run limit was reached") })
            assertTrue(report.warnings.any { it.contains("no evidence could be read") })
        }

    private fun verdict(
        accuracy: Double,
        detail: String = DETAIL_DURABLE,
    ): DecisionResponse =
        DecisionResponse(
            "test",
            mapOf(
                ACCURATE_KEY to DecisionAnswer.Noul(accuracy),
                DETAIL_KEY to DecisionAnswer.Choice(detail, mapOf(detail to 0.95), 0.95),
            ),
            DecisionUsage(0, 0),
        )
}
