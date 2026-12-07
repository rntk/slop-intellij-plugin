package dev.insight.knowledge

import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.ControlFlowException
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionQuestion
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.llm.CompletionRequest
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DistillOrganizerTest {
    // ---- submit -------------------------------------------------------------------------------------------------

    @Test fun `submit records an accepted op and emits Submitted`() =
        runBlockingWithTimeout {
            val f = Fixture()
            val entry = f.organizer.submit(KnowledgeOp.Add(claim("c1", PARSER)))
            assertTrue(entry.verdict.accepted)
            assertEquals(listOf(entry), f.organizer.entries)
            assertEquals(listOf<DistillEvent>(DistillEvent.Submitted(entry)), f.events)
            assertEquals(ACTOR, entry.actor)
        }

    @Test fun `submit emits Rejected for a refused op and keeps it in the entries`() =
        runBlockingWithTimeout {
            val f = Fixture()
            f.seed(claim("c1", PARSER))
            val entry = f.organizer.submit(KnowledgeOp.Add(claim("c2", PARSER)))
            assertFalse(entry.verdict.accepted)
            assertEquals(listOf<DistillEvent>(DistillEvent.Rejected(entry)), f.events)
            assertEquals(1, f.organizer.entries.size)
            assertNull(f.base.snapshot()["c2"])
        }

    @Test fun `entries returns a copy`() =
        runBlockingWithTimeout {
            val f = Fixture()
            val before = f.organizer.entries
            f.organizer.submit(KnowledgeOp.Add(claim("c1", PARSER)))
            assertTrue(before.isEmpty())
            assertEquals(1, f.organizer.entries.size)
        }

    @Test fun `submit stops when the coroutine is cancelled`() =
        runBlockingWithTimeout {
            val f = Fixture()
            val failure =
                runCatching {
                    coroutineScope {
                        cancel()
                        f.organizer.submit(KnowledgeOp.Add(claim("c1", PARSER)))
                    }
                }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertTrue(f.base.entries().isEmpty())
        }

    @Test fun `organize stops when the coroutine is cancelled`() =
        runBlockingWithTimeout {
            val f = Fixture()
            val failure =
                runCatching {
                    coroutineScope {
                        cancel()
                        f.organizer.organize("src", listOf(DistillProposal.Confirm(WORKER, "c1")))
                    }
                }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertTrue(f.warnings.isEmpty())
        }

    // ---- organize: empty input and inactive claims ------------------------------------------------------------

    @Test fun `organize with no proposals does nothing`() =
        runBlockingWithTimeout {
            val decisions = decisions()
            val f = Fixture(decisions)
            f.organizer.organize("src", emptyList())
            assertTrue(f.organizer.entries.isEmpty())
            assertTrue(f.events.isEmpty())
            assertEquals(0, decisions.requests)
            assertEquals(0, f.organizer.duplicates)
        }

    @Test fun `proposals about unknown or inactive claims are skipped with a warning`() =
        runBlockingWithTimeout {
            val f = Fixture(decisions())
            f.seed(claim("c1", PARSER))
            f.base.submit(KnowledgeOp.Retire("c1", "gone", RetireEvidence.AnchorsGone(listOf("src/Parser.kt"))), "drift")
            f.organizer.organize(
                "src",
                listOf(
                    DistillProposal.Confirm(WORKER, "c1"),
                    DistillProposal.Revise(WORKER, "missing", "New text", "why"),
                    DistillProposal.Refute(WORKER, "c1", "why", "ev"),
                ),
            )
            assertEquals(3, f.warnings.size)
            assertTrue(f.warnings.all { it == "Skipped a proposal of $WORKER about a claim that is no longer active." })
            assertTrue(f.organizer.entries.isEmpty())
        }

    // ---- confirm --------------------------------------------------------------------------------------------------

    @Test fun `confirming an unchanged live claim is a no-op`() =
        runBlockingWithTimeout {
            val decisions = decisions()
            val f = Fixture(decisions)
            f.seed(claim("c1", PARSER))
            f.organizer.organize("src", listOf(DistillProposal.Confirm(WORKER, "c1")))
            assertTrue(f.organizer.entries.isEmpty())
            assertEquals(0, decisions.requests)
            assertTrue(f.warnings.isEmpty())
        }

    @Test fun `a supported confirmation makes a suspect claim live with the refreshed anchors`() =
        runBlockingWithTimeout {
            val fresh = listOf(Anchor(AnchorKind.FILE, "src/Parser.kt", "new"))
            val f = Fixture(decisions("supports" to 0.9), current = mapOf("c1" to fresh))
            f.seed(claim("c1", PARSER))
            f.suspect("c1")
            f.organizer.organize("src", listOf(DistillProposal.Confirm(WORKER, "c1")))
            val after = f.base.snapshot()["c1"]!!
            assertEquals(ClaimStatus.Live, after.status)
            assertEquals(fresh, after.anchors)
            assertEquals(1, f.organizer.entries.size)
            assertTrue(f.warnings.isEmpty())
        }

    @Test fun `a live claim with refreshed anchors is confirmed to update them`() =
        runBlockingWithTimeout {
            val fresh = listOf(Anchor(AnchorKind.FILE, "src/Parser.kt", "new"))
            val f = Fixture(decisions("supports" to 0.7), current = mapOf("c1" to fresh))
            f.seed(claim("c1", PARSER))
            f.organizer.organize("src", listOf(DistillProposal.Confirm(WORKER, "c1")))
            assertEquals(fresh, f.base.snapshot()["c1"]!!.anchors)
            assertTrue(
                f.organizer.entries
                    .single()
                    .op is KnowledgeOp.Confirm,
            )
        }

    @Test fun `an unsupported confirmation leaves the claim suspect and warns`() =
        runBlockingWithTimeout {
            val f = Fixture(decisions("supports" to 0.4))
            f.seed(claim("c1", PARSER))
            f.suspect("c1")
            f.organizer.organize("src", listOf(DistillProposal.Confirm(WORKER, "c1")))
            assertTrue(f.base.snapshot()["c1"]!!.status is ClaimStatus.Suspect)
            assertEquals(
                listOf("The confirmation of c1 was not supported by the evidence (p=0.40); it stays suspect."),
                f.warnings,
            )
            assertTrue(f.organizer.entries.isEmpty())
        }

    @Test fun `a confirmation without an answer warns with no answer`() =
        runBlockingWithTimeout {
            val failing = failingDecide("boom")
            val f = Fixture(failing)
            f.seed(claim("c1", PARSER))
            f.suspect("c1")
            f.organizer.organize("src", listOf(DistillProposal.Confirm(WORKER, "c1")))
            assertEquals("Decisions failed for supports checks: boom", f.warnings.first())
            assertTrue(f.warnings.last().contains("(no answer)"))
            assertTrue(f.base.snapshot()["c1"]!!.status is ClaimStatus.Suspect)
        }

    @Test fun `confirmations without decisions warn once and change nothing`() =
        runBlockingWithTimeout {
            val f = Fixture(null)
            f.seed(claim("c1", PARSER), claim("c2", "The lexer skips blanks."))
            f.suspect("c1")
            f.suspect("c2")
            f.organizer.organize("src", listOf(DistillProposal.Confirm(WORKER, "c1"), DistillProposal.Confirm(WORKER, "c2")))
            assertEquals(
                listOf("Without decisions, confirmations are not applied; suspect claims stay suspect."),
                f.warnings,
            )
            assertTrue(f.organizer.entries.isEmpty())
        }

    @Test fun `a confirmation judges against the evidence text`() =
        runBlockingWithTimeout {
            val decisions = decisions("supports" to 0.9)
            val f = Fixture(decisions, evidence = { anchors, _ -> anchors.map { Evidence(it.ref, "excerpt of ${it.ref}\n") } })
            f.seed(claim("c1", PARSER))
            f.suspect("c1")
            f.organizer.organize("src", listOf(DistillProposal.Confirm(WORKER, "c1")))
            val fields = decisions.asked("supports").single()
            assertEquals(PARSER, fields["claim"].asString)
            assertEquals("### src/Parser.kt\nexcerpt of src/Parser.kt", fields["evidence"].asString)
        }

    @Test fun `unreadable or blank evidence is judged as no evidence`() =
        runBlockingWithTimeout {
            val decisions = decisions("supports" to 0.9)
            val f = Fixture(decisions, evidence = { _, _ -> throw IllegalStateException("nope") })
            f.seed(claim("c1", PARSER), claim("c2", "The lexer skips blanks.", anchors = listOf(Anchor(AnchorKind.FILE, "src/Lexer.kt"))))
            f.suspect("c1")
            f.organizer.organize("src", listOf(DistillProposal.Confirm(WORKER, "c1")))
            assertEquals("Could not read evidence for src/Parser.kt: nope", f.warnings.single())
            assertEquals("(no evidence could be read)", decisions.asked("supports").single()["evidence"].asString)

            val blank = decisions("supports" to 0.9)
            val g = Fixture(blank, evidence = { _, _ -> listOf(Evidence("src/Parser.kt", "   ")) })
            g.seed(claim("c1", PARSER))
            g.suspect("c1")
            g.organizer.organize("src", listOf(DistillProposal.Confirm(WORKER, "c1")))
            assertEquals("(no evidence could be read)", blank.asked("supports").single()["evidence"].asString)
        }

    @Test fun `evidence failures without a message report the exception class`() =
        runBlockingWithTimeout {
            val f = Fixture(decisions("supports" to 0.9), evidence = { _, _ -> throw IllegalStateException() })
            f.seed(claim("c1", PARSER))
            f.suspect("c1")
            f.organizer.organize("src", listOf(DistillProposal.Confirm(WORKER, "c1")))
            assertEquals("Could not read evidence for src/Parser.kt: IllegalStateException", f.warnings.single())
        }

    @Test fun `control flow and cancellation from the evidence provider propagate`() =
        runBlockingWithTimeout {
            val stop = object : RuntimeException(), ControlFlowException {}
            val f = Fixture(decisions("supports" to 0.9), evidence = { _, _ -> throw stop })
            f.seed(claim("c1", PARSER))
            f.suspect("c1")
            val failure = runCatching { f.organizer.organize("src", listOf(DistillProposal.Confirm(WORKER, "c1"))) }.exceptionOrNull()
            assertSame(stop, failure)

            val cancel = CancellationException("stop")
            val g = Fixture(decisions("supports" to 0.9), evidence = { _, _ -> throw cancel })
            g.seed(claim("c1", PARSER))
            g.suspect("c1")
            val cancelled = runCatching { g.organizer.organize("src", listOf(DistillProposal.Confirm(WORKER, "c1"))) }.exceptionOrNull()
            assertSame(cancel, cancelled)
        }

    // ---- revise ---------------------------------------------------------------------------------------------------

    @Test fun `a revision of a human claim only marks it suspect`() =
        runBlockingWithTimeout {
            val f = Fixture(decisions())
            f.seed(claim("c1", PARSER, origin = ClaimOrigin.HUMAN))
            f.organizer.organize("src", listOf(DistillProposal.Revise(WORKER, "c1", "The parser   sorts\ninput.", "order changed")))
            val after = f.base.snapshot()["c1"]!!
            assertEquals(PARSER, after.text)
            assertEquals(
                ClaimStatus.Suspect("Revision proposed by $WORKER: The parser sorts input. (order changed)"),
                after.status,
            )
        }

    @Test fun `a revision of a live generated claim is rewritten with refreshed anchors`() =
        runBlockingWithTimeout {
            val fresh = listOf(Anchor(AnchorKind.FILE, "src/Parser.kt", "new"))
            val f = Fixture(decisions(), current = mapOf("c1" to fresh))
            f.seed(claim("c1", PARSER, source = "flows/x.md"))
            f.organizer.organize("src", listOf(DistillProposal.Revise(WORKER, "c1", "The parser keeps the input order.", "wording")))
            val old = f.base.snapshot()["c1"]!!
            val to =
                f.base
                    .snapshot()
                    .active()
                    .single()
            assertEquals(ClaimStatus.Superseded(listOf(to.id)), old.status)
            assertEquals("The parser keeps the input order.", to.text)
            assertEquals(ClaimStatus.Live, to.status)
            assertEquals(ClaimOrigin.GENERATED, to.origin)
            assertEquals(fresh, to.anchors)
            assertNull(to.source)
            assertEquals("src", to.area)
        }

    @Test fun `a revision keeps the old anchors when none were refreshed`() =
        runBlockingWithTimeout {
            val f = Fixture(decisions())
            val original = claim("c1", PARSER)
            f.seed(original)
            f.organizer.organize("src", listOf(DistillProposal.Revise(WORKER, "c1", "The parser keeps the input order.", "wording")))
            assertEquals(
                original.anchors,
                f.base
                    .snapshot()
                    .active()
                    .single()
                    .anchors,
            )
        }

    @Test fun `a rejected rewrite marks the claim suspect`() =
        runBlockingWithTimeout {
            val f = Fixture(decisions(guard = 0.2))
            f.seed(claim("c1", PARSER))
            f.organizer.organize("src", listOf(DistillProposal.Revise(WORKER, "c1", "The parser sorts input.", "it sorts")))
            assertEquals(2, f.organizer.entries.size)
            assertFalse(
                f.organizer.entries[0]
                    .verdict.accepted,
            )
            assertTrue(f.events.first() is DistillEvent.Rejected)
            val after = f.base.snapshot()["c1"]!!
            assertEquals(PARSER, after.text)
            assertEquals(ClaimStatus.Suspect("Revision not verified: it sorts"), after.status)
            assertEquals(
                1,
                f.base
                    .snapshot()
                    .claims.size,
            )
        }

    @Test fun `a rewrite without configured guard decisions is rejected and the claim marked suspect`() =
        runBlockingWithTimeout {
            val f = Fixture(null)
            f.seed(claim("c1", PARSER))
            f.organizer.organize("src", listOf(DistillProposal.Revise(WORKER, "c1", "The parser keeps order.", "r")))
            val rewrite = f.organizer.entries.first()
            assertTrue((rewrite.verdict as Verdict.Rejected).reason.contains("decisions are not configured"))
            assertTrue(f.base.snapshot()["c1"]!!.status is ClaimStatus.Suspect)
        }

    @Test fun `revising a suspect claim needs support from current evidence`() =
        runBlockingWithTimeout {
            val fresh = listOf(Anchor(AnchorKind.FILE, "src/Parser.kt", "new"))
            val f = Fixture(decisions("supports" to 0.7), current = mapOf("c1" to fresh))
            f.seed(claim("c1", PARSER))
            f.suspect("c1")
            f.organizer.organize("src", listOf(DistillProposal.Revise(WORKER, "c1", "The parser keeps order.", "r")))
            val to =
                f.base
                    .snapshot()
                    .active()
                    .single()
            assertEquals("The parser keeps order.", to.text)
            assertEquals(ClaimStatus.Live, to.status)
            assertTrue(f.warnings.isEmpty())
        }

    @Test fun `an unsupported revision of a suspect claim is dropped with a warning`() =
        runBlockingWithTimeout {
            val fresh = listOf(Anchor(AnchorKind.FILE, "src/Parser.kt", "new"))
            val f = Fixture(decisions("supports" to 0.3), current = mapOf("c1" to fresh))
            f.seed(claim("c1", PARSER))
            f.suspect("c1")
            f.organizer.organize("src", listOf(DistillProposal.Revise(WORKER, "c1", "The parser keeps order.", "r")))
            assertEquals(
                listOf("The revision of c1 was not supported by current evidence (p=0.30); it stays suspect."),
                f.warnings,
            )
            assertTrue(f.organizer.entries.isEmpty())
        }

    @Test fun `revising a suspect claim without refreshed anchors or decisions does not ask the judge`() =
        runBlockingWithTimeout {
            val decisions = decisions("supports" to 0.9)
            val f = Fixture(decisions)
            f.seed(claim("c1", PARSER))
            f.suspect("c1")
            f.organizer.organize("src", listOf(DistillProposal.Revise(WORKER, "c1", "The parser keeps order.", "r")))
            assertEquals(0, decisions.asked("supports").size)
            assertTrue(f.warnings.single().contains("(no answer)"))

            val g = Fixture(null, current = mapOf("c1" to listOf(Anchor(AnchorKind.FILE, "src/Parser.kt"))))
            g.seed(claim("c1", PARSER))
            g.suspect("c1")
            g.organizer.organize("src", listOf(DistillProposal.Revise(WORKER, "c1", "The parser keeps order.", "r")))
            assertTrue(g.warnings.single().contains("(no answer)"))
            assertTrue(g.organizer.entries.isEmpty())
        }

    @Test fun `revising a suspect claim whose evidence is unreadable warns`() =
        runBlockingWithTimeout {
            val f =
                Fixture(
                    decisions("supports" to 0.9),
                    current = mapOf("c1" to listOf(Anchor(AnchorKind.FILE, "src/Parser.kt"))),
                    evidence = { _, _ -> emptyList() },
                )
            f.seed(claim("c1", PARSER))
            f.suspect("c1")
            f.organizer.organize("src", listOf(DistillProposal.Revise(WORKER, "c1", "The parser keeps order.", "r")))
            assertEquals("The revision of c1 was not supported by current evidence (no answer); it stays suspect.", f.warnings.single())
        }

    // ---- refute ---------------------------------------------------------------------------------------------------

    @Test fun `a refutation without decisions marks the claim suspect as not verified`() =
        runBlockingWithTimeout {
            val f = Fixture(null)
            f.seed(claim("c1", PARSER))
            f.organizer.organize("src", listOf(DistillProposal.Refute(WORKER, "c1", "it  does\nnot", "ev")))
            assertEquals(
                ClaimStatus.Suspect("Refuted by $WORKER: it does not (not verified)"),
                f.base.snapshot()["c1"]!!.status,
            )
        }

    @Test fun `a confident refutation retires a generated claim`() =
        runBlockingWithTimeout {
            val f = Fixture(decisions("refutes" to 0.8))
            f.seed(claim("c1", PARSER))
            f.organizer.organize("src", listOf(DistillProposal.Refute(WORKER, "c1", "no sorting", "Parser.kt:10")))
            assertEquals(
                ClaimStatus.Retired("no sorting", RetireEvidence.Contradicted(0.8, "no sorting; evidence: Parser.kt:10")),
                f.base.snapshot()["c1"]!!.status,
            )
        }

    @Test fun `a confident refutation only marks a human claim suspect`() =
        runBlockingWithTimeout {
            val f = Fixture(decisions("refutes" to 0.95))
            f.seed(claim("c1", PARSER, origin = ClaimOrigin.HUMAN))
            f.organizer.organize("src", listOf(DistillProposal.Refute(WORKER, "c1", "no sorting", "ev")))
            assertEquals(ClaimStatus.Suspect("Refuted by $WORKER: no sorting (p=0.95)"), f.base.snapshot()["c1"]!!.status)
            assertEquals(1, f.organizer.entries.size)
        }

    @Test fun `a middling refutation marks a generated claim suspect`() =
        runBlockingWithTimeout {
            val f = Fixture(decisions("refutes" to 0.5))
            f.seed(claim("c1", PARSER))
            f.organizer.organize("src", listOf(DistillProposal.Refute(WORKER, "c1", "maybe", "ev")))
            assertEquals(ClaimStatus.Suspect("Refuted by $WORKER: maybe (p=0.50)"), f.base.snapshot()["c1"]!!.status)
        }

    @Test fun `a weak refutation leaves the claim unchanged and warns`() =
        runBlockingWithTimeout {
            val f = Fixture(decisions("refutes" to 0.49))
            f.seed(claim("c1", PARSER))
            f.organizer.organize("src", listOf(DistillProposal.Refute(WORKER, "c1", "doubt", "ev")))
            assertEquals(ClaimStatus.Live, f.base.snapshot()["c1"]!!.status)
            assertEquals(
                listOf("The refutation of c1 by $WORKER was not confirmed by the evidence (p=0.49); it is unchanged."),
                f.warnings,
            )
            assertTrue(f.organizer.entries.isEmpty())
        }

    @Test fun `a failed refutation judgment falls back to an unverified suspect mark`() =
        runBlockingWithTimeout {
            val f = Fixture(failingDecide("down"))
            f.seed(claim("c1", PARSER))
            f.organizer.organize("src", listOf(DistillProposal.Refute(WORKER, "c1", "r", "ev")))
            assertEquals("Decisions failed for refutes checks: down", f.warnings.single())
            assertEquals(ClaimStatus.Suspect("Refuted by $WORKER: r (not verified)"), f.base.snapshot()["c1"]!!.status)
        }

    @Test fun `a retirement rejected by the guard falls back to a suspect mark`() =
        runBlockingWithTimeout {
            // The organizer retires from 0.5, but the guard demands 0.8 for a contradiction.
            val f = Fixture(decisions("refutes" to 0.6), limits = DistillLimits(refuteConfidence = 0.5, suspectConfidence = 0.5))
            f.seed(claim("c1", PARSER))
            f.organizer.organize("src", listOf(DistillProposal.Refute(WORKER, "c1", "r", "ev")))
            val (retire, mark) = f.organizer.entries
            assertFalse(retire.verdict.accepted)
            assertTrue(mark.verdict.accepted)
            assertEquals(ClaimStatus.Suspect("Refuted by $WORKER: r (p=0.60)"), f.base.snapshot()["c1"]!!.status)
            assertTrue(f.events.first() is DistillEvent.Rejected)
        }

    @Test fun `refutation evidence prefers refreshed anchors`() =
        runBlockingWithTimeout {
            val seen = mutableListOf<List<Anchor>>()
            val fresh = listOf(Anchor(AnchorKind.FILE, "src/Moved.kt", "m"))
            val f =
                Fixture(
                    decisions("refutes" to 0.1),
                    current = mapOf("c1" to fresh),
                    evidence = { anchors, _ ->
                        seen += anchors
                        emptyList()
                    },
                )
            f.seed(claim("c1", PARSER))
            f.organizer.organize("src", listOf(DistillProposal.Refute(WORKER, "c1", "r", "ev")))
            assertEquals(listOf(fresh), seen)
        }

    // ---- new claims -----------------------------------------------------------------------------------------------

    @Test fun `a proposal is added as a generated claim with resolved anchors`() =
        runBlockingWithTimeout {
            val resolver =
                AnchorResolver { anchor ->
                    when {
                        "Gone" in anchor.ref -> AnchorState.Gone
                        "Boom" in anchor.ref -> throw IllegalStateException("resolver")
                        "Old" in anchor.ref -> AnchorState.Moved("src/New.kt", "m")
                        else -> AnchorState.Present("fp")
                    }
                }
            val f = Fixture(null, resolver = resolver)
            f.organizer.organize(
                "src",
                listOf(
                    propose(
                        PARSER,
                        "src/Gone.kt",
                        "src/Boom.kt",
                        "src/Old.kt",
                        "src/Real.kt",
                        "src/New.kt",
                        citations = listOf(Citation("a.md")),
                    ),
                ),
            )
            val claim =
                f.base
                    .snapshot()
                    .active()
                    .single()
            assertEquals(PARSER, claim.text)
            assertEquals(ClaimOrigin.GENERATED, claim.origin)
            assertEquals(ClaimLevel.FILE, claim.level)
            assertEquals("src", claim.area)
            assertEquals(
                listOf(Anchor(AnchorKind.FILE, "src/New.kt", "m"), Anchor(AnchorKind.FILE, "src/Real.kt", "fp")),
                claim.anchors,
            )
            assertEquals(listOf(Citation("a.md")), claim.citations)
            assertTrue(f.warnings.isEmpty())
        }

    @Test fun `a proposal whose anchors are all gone is dropped with a warning`() =
        runBlockingWithTimeout {
            val f = Fixture(null, resolver = { AnchorState.Gone })
            f.organizer.organize("src", listOf(propose(PARSER, "src/A.kt", "src/B.kt"), propose("No anchors at all.")))
            assertEquals(
                listOf(
                    "Dropped a claim proposed by $WORKER: none of its anchors exist (src/A.kt, src/B.kt).",
                    "Dropped a claim proposed by $WORKER: none of its anchors exist ().",
                ),
                f.warnings,
            )
            assertTrue(f.organizer.entries.isEmpty())
        }

    @Test fun `control flow from the anchor resolver propagates`() =
        runBlockingWithTimeout {
            val stop = object : RuntimeException(), ControlFlowException {}
            val f = Fixture(null, resolver = { throw stop })
            val failure = runCatching { f.organizer.organize("src", listOf(propose(PARSER, "src/A.kt"))) }.exceptionOrNull()
            assertSame(stop, failure)
            val cancel = CancellationException("stop")
            val g = Fixture(null, resolver = { throw cancel })
            val cancelled = runCatching { g.organizer.organize("src", listOf(propose(PARSER, "src/A.kt"))) }.exceptionOrNull()
            assertSame(cancel, cancelled)
        }

    @Test fun `identical texts without decisions merge into one claim`() =
        runBlockingWithTimeout {
            val f = Fixture(null)
            f.organizer.organize(
                "src",
                listOf(
                    propose(PARSER.lowercase().removeSuffix("."), "src/A.kt", citations = listOf(Citation("a.md"), Citation("c.md"))),
                    propose(PARSER, "src/B.kt", "src/A.kt", citations = listOf(Citation("b.md"), Citation("a.md"))),
                ),
            )
            val claim =
                f.base
                    .snapshot()
                    .active()
                    .single()
            assertEquals(PARSER, claim.text)
            assertEquals(listOf("src/A.kt", "src/B.kt"), claim.anchors.map { it.ref })
            assertEquals(listOf("a.md", "c.md", "b.md"), claim.citations.map { it.path })
            assertEquals(1, f.organizer.duplicates)
        }

    @Test fun `similar texts are not merged without decisions`() =
        runBlockingWithTimeout {
            val f = Fixture(null)
            f.organizer.organize(
                "src",
                listOf(propose(PARSER, "src/A.kt"), propose("The parser retains the input order always.", "src/A.kt")),
            )
            assertEquals(
                2,
                f.base
                    .snapshot()
                    .active()
                    .size,
            )
            assertEquals(0, f.organizer.duplicates)
        }

    @Test fun `similar texts judged the same merge into the richest wording`() =
        runBlockingWithTimeout {
            val decisions = decisions("same" to 0.8)
            val f = Fixture(decisions)
            f.organizer.organize(
                "src",
                listOf(
                    propose("Parser retains order.", "src/A.kt"),
                    propose("Parser retains input order.", "src/B.kt"),
                ),
            )
            val claim =
                f.base
                    .snapshot()
                    .active()
                    .single()
            assertEquals("Parser retains input order.", claim.text)
            assertEquals(listOf("src/A.kt", "src/B.kt"), claim.anchors.map { it.ref }.sorted())
            assertEquals(1, f.organizer.duplicates)
            assertEquals(1, decisions.asked("same").size)
        }

    @Test fun `similar texts judged below the threshold stay separate`() =
        runBlockingWithTimeout {
            val f = Fixture(decisions("same" to 0.79))
            f.organizer.organize(
                "src",
                listOf(propose("Parser retains order.", "src/A.kt"), propose("Parser retains input order.", "src/B.kt")),
            )
            assertEquals(
                2,
                f.base
                    .snapshot()
                    .active()
                    .size,
            )
            assertEquals(0, f.organizer.duplicates)
        }

    @Test fun `exact duplicates are merged without asking the judge`() =
        runBlockingWithTimeout {
            val decisions = decisions("same" to 0.0)
            val f = Fixture(decisions)
            f.organizer.organize("src", listOf(propose(PARSER, "src/A.kt"), propose(PARSER.lowercase(), "src/B.kt")))
            assertEquals(
                1,
                f.base
                    .snapshot()
                    .active()
                    .size,
            )
            assertEquals(0, decisions.asked("same").size)
        }

    @Test fun `a failing or incomplete same judgment keeps both claims`() =
        runBlockingWithTimeout {
            val f = Fixture(failingDecide("down"))
            f.organizer.organize(
                "src",
                listOf(propose("Parser retains order.", "src/A.kt"), propose("Parser retains input order.", "src/B.kt")),
            )
            // The guard has the same failing port, but adds need no decisions.
            assertEquals(
                2,
                f.base
                    .snapshot()
                    .active()
                    .size,
            )
            assertEquals(listOf("Decisions failed for same checks: down", "Decisions failed for contradict checks: down"), f.warnings)

            val g = Fixture(decisions("same" to null))
            g.organizer.organize(
                "src",
                listOf(propose("Parser retains order.", "src/A.kt"), propose("Parser retains input order.", "src/B.kt")),
            )
            assertEquals(
                2,
                g.base
                    .snapshot()
                    .active()
                    .size,
            )
        }

    @Test fun `a duplicate of an existing claim is counted and not added`() =
        runBlockingWithTimeout {
            val f = Fixture(null)
            f.seed(claim("c1", PARSER))
            f.organizer.organize("src", listOf(propose(PARSER.lowercase(), "src/Other.kt")))
            assertEquals(
                1,
                f.base
                    .snapshot()
                    .active()
                    .size,
            )
            assertEquals(1, f.organizer.duplicates)
            assertTrue(f.organizer.entries.isEmpty())
        }

    @Test fun `claims of other areas are not duplicates`() =
        runBlockingWithTimeout {
            val f = Fixture(null)
            f.seed(claim("c1", PARSER, area = "other"))
            f.organizer.organize("src", listOf(propose(PARSER, "src/A.kt")))
            assertEquals(
                2,
                f.base
                    .snapshot()
                    .active()
                    .size,
            )
            assertEquals(0, f.organizer.duplicates)
        }

    @Test fun `a richer duplicate rewrites a generated claim and merges its data`() =
        runBlockingWithTimeout {
            val f = Fixture(decisions("same" to 0.9))
            val old = Anchor(AnchorKind.FILE, "src/Old.kt", "h")
            f.seed(
                claim(
                    "c1",
                    "The parser retains input order",
                    anchors = listOf(old),
                    citations = listOf(Citation("old.md")),
                    tags = setOf("detail"),
                    stability = 0.7,
                ),
            )
            f.organizer.organize(
                "src",
                listOf(propose("The parser retains input order and reports errors.", "src/New.kt", citations = listOf(Citation("new.md")))),
            )
            val to =
                f.base
                    .snapshot()
                    .active()
                    .single()
            assertEquals(ClaimStatus.Superseded(listOf(to.id)), f.base.snapshot()["c1"]!!.status)
            assertEquals("The parser retains input order and reports errors.", to.text)
            assertEquals(listOf(Anchor(AnchorKind.FILE, "src/New.kt", "fp"), old), to.anchors)
            assertEquals(listOf(Citation("new.md"), Citation("old.md")), to.citations)
            assertEquals(setOf("detail"), to.tags)
            assertEquals(0.7, to.stability!!, 0.0)
            assertEquals(1, f.organizer.duplicates)
        }

    @Test fun `a richer duplicate does not rewrite a human claim`() =
        runBlockingWithTimeout {
            val f = Fixture(decisions("same" to 0.9))
            f.seed(claim("c1", "The parser retains input order", origin = ClaimOrigin.HUMAN))
            f.organizer.organize("src", listOf(propose("The parser retains input order and reports errors.", "src/New.kt")))
            assertEquals(
                "The parser retains input order",
                f.base
                    .snapshot()
                    .active()
                    .single()
                    .text,
            )
            assertEquals(1, f.organizer.duplicates)
            assertTrue(f.organizer.entries.isEmpty())
        }

    @Test fun `a poorer duplicate does not rewrite a generated claim`() =
        runBlockingWithTimeout {
            val f = Fixture(decisions("same" to 0.9))
            f.seed(claim("c1", "The parser retains input order and reports errors."))
            f.organizer.organize("src", listOf(propose("The parser retains input order", "src/New.kt")))
            assertEquals(ClaimStatus.Live, f.base.snapshot()["c1"]!!.status)
            assertTrue(f.organizer.entries.isEmpty())
        }

    @Test fun `a rewrite rejected by the guard leaves the existing claim`() =
        runBlockingWithTimeout {
            val f = Fixture(decisions("same" to 0.9, guard = 0.2))
            f.seed(claim("c1", "The parser retains input order"))
            f.organizer.organize("src", listOf(propose("The parser retains input order and reports errors.", "src/New.kt")))
            assertEquals(ClaimStatus.Live, f.base.snapshot()["c1"]!!.status)
            assertEquals(
                1,
                f.base
                    .snapshot()
                    .active()
                    .size,
            )
            assertFalse(
                f.organizer.entries
                    .single()
                    .verdict.accepted,
            )
        }

    @Test fun `a richer duplicate of a suspect claim needs supporting evidence`() =
        runBlockingWithTimeout {
            val unsupported = Fixture(decisions("same" to 0.9, "supports" to 0.3))
            unsupported.seed(claim("c1", "The parser retains input order"))
            unsupported.suspect("c1")
            unsupported.organizer.organize("src", listOf(propose("The parser retains input order and reports errors.", "src/New.kt")))
            assertTrue(unsupported.base.snapshot()["c1"]!!.status is ClaimStatus.Suspect)
            assertTrue(unsupported.organizer.entries.isEmpty())
            assertTrue(unsupported.warnings.single().startsWith("The revision of c1 was not supported by current evidence (p=0.30)"))

            val supported = Fixture(decisions("same" to 0.9, "supports" to 0.9))
            supported.seed(claim("c1", "The parser retains input order"))
            supported.suspect("c1")
            supported.organizer.organize("src", listOf(propose("The parser retains input order and reports errors.", "src/New.kt")))
            val to =
                supported.base
                    .snapshot()
                    .active()
                    .single()
            assertEquals("The parser retains input order and reports errors.", to.text)
            assertEquals(ClaimStatus.Live, to.status)
            assertEquals(listOf("src/New.kt"), to.anchors.map { it.ref })
        }

    // ---- conflicts ------------------------------------------------------------------------------------------------

    @Test fun `a new claim contradicting an existing one makes both suspect`() =
        runBlockingWithTimeout {
            val f = Fixture(decisions("contradict" to 0.8))
            f.seed(claim("c1", "The parser retains input order."))
            f.organizer.organize("src", listOf(propose("The parser reorders input.", "src/A.kt")))
            val active = f.base.snapshot().active()
            assertEquals(2, active.size)
            assertTrue(active.all { it.status is ClaimStatus.Suspect })
            assertTrue(
                active.all { (it.status as ClaimStatus.Suspect).reason.endsWith("Judged contradictory (p=0.80)") },
            )
            assertTrue(
                f.organizer.entries
                    .last()
                    .op is KnowledgeOp.Contradict,
            )
        }

    @Test fun `contradiction answers below the threshold or missing change nothing`() =
        runBlockingWithTimeout {
            for (answer in listOf(0.79, null)) {
                val f = Fixture(decisions("contradict" to answer))
                f.seed(claim("c1", "The parser retains input order."))
                f.organizer.organize("src", listOf(propose("The parser reorders input.", "src/A.kt")))
                assertTrue(
                    f.base
                        .snapshot()
                        .active()
                        .all { it.status == ClaimStatus.Live },
                )
            }
        }

    @Test fun `without decisions contradictions are not checked`() =
        runBlockingWithTimeout {
            val f = Fixture(null)
            f.seed(claim("c1", "The parser retains input order."))
            f.organizer.organize("src", listOf(propose("The parser reorders input.", "src/A.kt")))
            assertTrue(
                f.base
                    .snapshot()
                    .active()
                    .all { it.status == ClaimStatus.Live },
            )
            assertEquals(
                2,
                f.base
                    .snapshot()
                    .active()
                    .size,
            )
        }

    @Test fun `only pairs involving a new claim are checked for contradictions`() =
        runBlockingWithTimeout {
            val decisions = decisions("contradict" to 0.99)
            val f = Fixture(decisions)
            f.seed(claim("c1", "The parser retains input order."), claim("c2", "The parser reorders input."))
            f.organizer.organize("src", listOf(propose("Lexer skips blanks.", "src/A.kt")))
            assertEquals(0, decisions.asked("contradict").size)
        }

    @Test fun `no contradiction check happens when nothing was added`() =
        runBlockingWithTimeout {
            val decisions = decisions("contradict" to 0.99)
            val f = Fixture(decisions)
            f.seed(claim("c1", PARSER))
            f.organizer.organize("src", listOf(propose(PARSER, "src/A.kt")))
            assertEquals(0, decisions.asked("contradict").size)
        }

    @Test fun `a claim judged the same as the one it rewrote is not a contradiction`() =
        runBlockingWithTimeout {
            val decisions = decisions("same" to 0.9, "contradict" to 0.99)
            val f = Fixture(decisions)
            f.seed(claim("c1", "The parser retains input order"), claim("c2", "The parser retains input order always"))
            f.organizer.organize("src", listOf(propose("The parser retains input order and reports errors.", "src/New.kt")))
            // c1 is rewritten; c2 stays active but was judged the same as the new claim, so no contradiction is asked.
            assertEquals(0, decisions.asked("contradict").size)
            assertTrue(
                f.base
                    .snapshot()
                    .active()
                    .all { it.status == ClaimStatus.Live },
            )
            assertEquals(
                2,
                f.base
                    .snapshot()
                    .active()
                    .size,
            )
        }

    // ---- lift -----------------------------------------------------------------------------------------------------

    @Test fun `lifting a shared idea adds a parent claim and keeps the children`() =
        runBlockingWithTimeout {
            val requests = mutableListOf<CompletionRequest>()
            val f =
                Fixture(
                    null,
                    complete = {
                        requests += it
                        Completion("""{"level": "flow", "text": "Modules keep input order."}""")
                    },
                )
            f.proposeShared()
            f.organizer.lift("", setOf("a", "b"))
            assertEquals(1, f.organizer.lifted)
            val parent =
                f.base
                    .snapshot()
                    .inArea("")
                    .single()
            assertEquals("Modules keep input order.", parent.text)
            assertEquals(ClaimLevel.FLOW, parent.level)
            assertEquals(ClaimOrigin.GENERATED, parent.origin)
            assertEquals(setOf(DistillOrganizer.LIFTED_TAG), parent.tags)
            assertEquals(listOf("a/A.kt", "b/B.kt"), parent.anchors.map { it.ref })
            assertEquals(
                2,
                f.base
                    .snapshot()
                    .active()
                    .count { it.area in setOf("a", "b") },
            )
            val message =
                requests
                    .single()
                    .messages
                    .last()
                    .content
            assertTrue(message.contains("[a] $PARSER") && message.contains("[b] $PARSER"))
        }

    @Test fun `lifting needs at least two child areas`() =
        runBlockingWithTimeout {
            var calls = 0
            val f =
                Fixture(null, complete = {
                    calls++
                    Completion("none")
                })
            f.organizer.organize("a", listOf(propose(PARSER, "a/A.kt"), propose("The lexer skips blanks.", "a/B.kt")))
            f.organizer.lift("", setOf("a", "b"))
            f.organizer.lift("", emptySet())
            assertEquals(0, calls)
            assertEquals(0, f.organizer.lifted)
        }

    @Test fun `lifting only considers groups with a claim added in this run`() =
        runBlockingWithTimeout {
            var calls = 0
            val f =
                Fixture(null, complete = {
                    calls++
                    Completion("""{"text": "Shared."}""")
                })
            f.seed(claim("a1", PARSER, area = "a"), claim("b1", PARSER, area = "b"))
            f.organizer.lift("", setOf("a", "b"))
            assertEquals(0, calls)
            assertEquals(0, f.organizer.lifted)
        }

    @Test fun `without decisions only identical texts group for lifting`() =
        runBlockingWithTimeout {
            var calls = 0
            val f =
                Fixture(null, complete = {
                    calls++
                    Completion("""{"text": "Shared."}""")
                })
            f.organizer.organize("a", listOf(propose("Parser retains input order.", "a/A.kt")))
            f.organizer.organize("b", listOf(propose("Scanner retains input order.", "b/B.kt")))
            f.organizer.lift("", setOf("a", "b"))
            assertEquals(0, calls)
        }

    @Test fun `similar texts of different children group when judged the same`() =
        runBlockingWithTimeout {
            val decisions = decisions("same" to 0.9, "entails" to 0.9)
            val f = Fixture(decisions, complete = { Completion("""{"text": "Components retain input order."}""") })
            f.organizer.organize("a", listOf(propose("Parser retains input order.", "a/A.kt")))
            f.organizer.organize("b", listOf(propose("Scanner retains input order.", "b/B.kt")))
            f.organizer.lift("", setOf("a", "b"))
            assertEquals(1, f.organizer.lifted)
            val premise = decisions.asked("entails").single()["premise"].asString
            assertEquals("- [a] Parser retains input order.\n- [b] Scanner retains input order.", premise)
            assertEquals("Components retain input order.", decisions.asked("entails").single()["hypothesis"].asString)
            assertEquals(
                ClaimLevel.MODULE,
                f.base
                    .snapshot()
                    .inArea("")
                    .single()
                    .level,
            )
        }

    @Test fun `a lifted claim must meet the liftThreshold`() =
        runBlockingWithTimeout {
            var calls = 0
            val f =
                Fixture(null, limits = DistillLimits(liftThreshold = 3), complete = {
                    calls++
                    Completion("""{"text": "Shared."}""")
                })
            f.proposeShared()
            f.organizer.lift("", setOf("a", "b"))
            assertEquals(0, calls)
        }

    @Test fun `a declined or unreadable lift answer adds nothing`() =
        runBlockingWithTimeout {
            for (answer in listOf("none", """{"text": null}""", "")) {
                val f = Fixture(null, complete = { Completion(answer) })
                f.proposeShared()
                f.organizer.lift("", setOf("a", "b"))
                assertEquals("answer '$answer'", 0, f.organizer.lifted)
                assertTrue(
                    f.base
                        .snapshot()
                        .inArea("")
                        .isEmpty(),
                )
                assertTrue(f.warnings.isEmpty())
            }
        }

    @Test fun `a too long lifted claim is skipped with a warning`() =
        runBlockingWithTimeout {
            val long = "x".repeat(401)
            val f = Fixture(null, complete = { Completion("""{"text": "$long"}""") })
            f.proposeShared()
            f.organizer.lift("src", setOf("a", "b"))
            assertEquals(listOf("Skipped a lifted claim for 'src': it is longer than 400 characters."), f.warnings)
            assertEquals(0, f.organizer.lifted)
        }

    @Test fun `a lifted claim not supported by its children is skipped`() =
        runBlockingWithTimeout {
            val low = Fixture(decisions("entails" to 0.79), complete = { Completion("""{"text": "Shared."}""") })
            low.proposeShared()
            low.organizer.lift("", setOf("a", "b"))
            assertEquals(listOf("Skipped a lifted claim for '' that its child claims do not support (p=0.79)."), low.warnings)
            assertEquals(0, low.organizer.lifted)

            val missing = Fixture(decisions("entails" to null), complete = { Completion("""{"text": "Shared."}""") })
            missing.proposeShared()
            missing.organizer.lift("", setOf("a", "b"))
            assertTrue(missing.warnings.single().endsWith("(no answer)."))

            val edge = Fixture(decisions("entails" to 0.8), complete = { Completion("""{"text": "Shared."}""") })
            edge.proposeShared()
            edge.organizer.lift("", setOf("a", "b"))
            assertEquals(1, edge.organizer.lifted)
        }

    @Test fun `a lifted claim duplicating a parent claim is skipped`() =
        runBlockingWithTimeout {
            val f = Fixture(null, complete = { Completion("""{"text": "modules keep input order"}""") })
            f.seed(claim("p1", "Modules keep input order.", area = "", anchors = emptyList()))
            f.proposeShared()
            f.organizer.lift("", setOf("a", "b"))
            assertEquals(0, f.organizer.lifted)
            assertTrue(f.events.none { it is DistillEvent.Rejected })
            assertEquals(
                1,
                f.base
                    .snapshot()
                    .inArea("")
                    .size,
            )
        }

    @Test fun `a lifted claim judged the same as a parent claim is skipped`() =
        runBlockingWithTimeout {
            val f =
                Fixture(
                    decisions("same" to 0.9, "entails" to 0.9),
                    complete = { Completion("""{"text": "Modules keep input order always."}""") },
                )
            f.seed(claim("p1", "Modules keep input order.", area = "", anchors = emptyList()))
            f.proposeShared()
            f.organizer.lift("", setOf("a", "b"))
            assertEquals(0, f.organizer.lifted)
            assertEquals(
                1,
                f.base
                    .snapshot()
                    .inArea("")
                    .size,
            )
        }

    @Test fun `a unrelated parent claim does not block a lift`() =
        runBlockingWithTimeout {
            val f =
                Fixture(decisions("same" to 0.9, "entails" to 0.9), complete = { Completion("""{"text": "Modules keep input order."}""") })
            f.seed(claim("p1", "Build uses Gradle.", area = "", anchors = emptyList()))
            f.proposeShared()
            f.organizer.lift("", setOf("a", "b"))
            assertEquals(1, f.organizer.lifted)
        }

    @Test fun `a failing lift completion warns with the area name`() =
        runBlockingWithTimeout {
            val f = Fixture(null, complete = { throw IllegalStateException("down") })
            f.proposeShared()
            f.organizer.lift("", setOf("a", "b"))
            assertEquals(listOf("Lifting for '(root)' failed: down"), f.warnings)

            val g = Fixture(null, complete = { throw IllegalStateException() })
            g.proposeShared()
            g.organizer.lift("pkg", setOf("a", "b"))
            assertEquals(listOf("Lifting for 'pkg' failed: IllegalStateException"), g.warnings)
            assertEquals(0, g.organizer.lifted)
        }

    @Test fun `control flow and cancellation from the lift completion propagate`() =
        runBlockingWithTimeout {
            val stop = object : RuntimeException(), ControlFlowException {}
            val f = Fixture(null, complete = { throw stop })
            f.proposeShared()
            assertSame(stop, runCatching { f.organizer.lift("", setOf("a", "b")) }.exceptionOrNull())

            val cancel = CancellationException("stop")
            val g = Fixture(null, complete = { throw cancel })
            g.proposeShared()
            assertSame(cancel, runCatching { g.organizer.lift("", setOf("a", "b")) }.exceptionOrNull())
        }

    @Test fun `lifting stops when the coroutine is cancelled`() =
        runBlockingWithTimeout {
            var calls = 0
            val f =
                Fixture(null, complete = {
                    calls++
                    Completion("""{"text": "Shared."}""")
                })
            f.proposeShared()
            val failure =
                runCatching {
                    coroutineScope {
                        cancel()
                        f.organizer.lift("", setOf("a", "b"))
                    }
                }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(0, calls)
        }

    @Test fun `suspect claims are not lifted`() =
        runBlockingWithTimeout {
            var calls = 0
            val f =
                Fixture(null, complete = {
                    calls++
                    Completion("""{"text": "Shared."}""")
                })
            f.proposeShared()
            f.suspect(
                f.base
                    .snapshot()
                    .inArea("a")
                    .single()
                    .id,
            )
            f.organizer.lift("", setOf("a", "b"))
            assertEquals(0, calls)
        }

    // ---- fixtures ---------------------------------------------------------------------------------------------------

    private inner class Fixture(
        decide: FakeDecisions? = null,
        limits: DistillLimits = DistillLimits(),
        current: Map<String, List<Anchor>> = emptyMap(),
        resolver: AnchorResolver = AnchorResolver { AnchorState.Present("fp") },
        evidence: EvidenceProvider = EvidenceProvider { anchors, _ -> anchors.map { Evidence(it.ref, "excerpt of ${it.ref}") } },
        complete: CompletionFn = { Completion("none") },
    ) {
        val events = mutableListOf<DistillEvent>()
        val warnings = mutableListOf<String>()
        val base = KnowledgeBase(InMemoryKnowledgeStore(), RatchetGuard(decide?.fn))
        val organizer =
            DistillOrganizer(
                base,
                resolver,
                evidence,
                decide?.let { DistillJudge(it.fn, limits.decisionBatchSize) { message -> warnings += message } },
                complete,
                limits,
                current,
                { events += it },
                { warnings += it },
            )

        suspend fun seed(vararg claims: Claim) {
            for (claim in claims) check(base.submit(KnowledgeOp.Add(claim), "user").verdict.accepted)
        }

        suspend fun suspect(id: String) {
            check(base.submit(KnowledgeOp.MarkSuspect(id, "stale"), "drift").verdict.accepted)
        }

        /** The same claim proposed in child areas a and b, so a lift sees a new group. */
        suspend fun proposeShared() {
            organizer.organize("a", listOf(propose(PARSER, "a/A.kt", actor = "worker:a")))
            organizer.organize("b", listOf(propose(PARSER, "b/B.kt", actor = "worker:b")))
        }
    }

    /** Answers decision questions by kind (the key prefix, such as `same` or `rewrite`); records every question. */
    private class FakeDecisions(
        private val answer: (kind: String, fields: JsonObject) -> Double?,
    ) {
        var requests = 0
        private val questions = mutableListOf<Pair<String, JsonObject>>()

        val fn: DecisionFn = { request ->
            requests++
            val answers = mutableMapOf<String, DecisionAnswer>()
            for ((key, question) in request.questions) {
                val kind = key.substringBefore('_')
                val fields = (question as DecisionQuestion.Noul).instructions.asJsonObject
                questions += kind to fields
                answer(kind, fields)?.let { answers[key] = DecisionAnswer.Noul(it) }
            }
            DecisionResponse("test", answers, DecisionUsage(1, 1))
        }

        fun asked(kind: String): List<JsonObject> = questions.filter { it.first == kind }.map { it.second }
    }

    private fun decisions(
        vararg byKind: Pair<String, Double?>,
        guard: Double? = 0.95,
    ): FakeDecisions {
        val answers = byKind.toMap()
        return FakeDecisions { kind, _ -> if (kind in GUARD_KINDS) guard else answers[kind] }
    }

    /** Every decisions request fails; the guard sees the failure too. */
    private fun failingDecide(message: String): FakeDecisions = FakeDecisions { _, _ -> throw IllegalStateException(message) }

    private fun claim(
        id: String,
        text: String,
        area: String = "src",
        origin: ClaimOrigin = ClaimOrigin.GENERATED,
        anchors: List<Anchor> = listOf(Anchor(AnchorKind.FILE, "src/Parser.kt", "h0")),
        citations: List<Citation> = emptyList(),
        tags: Set<String> = emptySet(),
        stability: Double? = null,
        source: String? = null,
    ) = Claim(id, text, ClaimLevel.FILE, origin, area, anchors, citations, tags, stability, ClaimStatus.Live, source)

    private fun propose(
        text: String,
        vararg refs: String,
        citations: List<Citation> = emptyList(),
        actor: String = WORKER,
    ) = DistillProposal.Propose(actor, text, ClaimLevel.FILE, refs.map { Anchor(AnchorKind.FILE, it) }, citations)

    private companion object {
        const val ACTOR = DistillOrganizer.ACTOR
        const val WORKER = "worker:src"
        const val PARSER = "The parser retains input order."
        val GUARD_KINDS = setOf("rewrite", "original", "merged", "parts")
    }
}
