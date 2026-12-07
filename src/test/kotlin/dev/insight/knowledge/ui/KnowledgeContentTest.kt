package dev.insight.knowledge.ui

import dev.insight.knowledge.Anchor
import dev.insight.knowledge.AnchorKind
import dev.insight.knowledge.Claim
import dev.insight.knowledge.ClaimLevel
import dev.insight.knowledge.ClaimOrigin
import dev.insight.knowledge.ClaimStatus
import dev.insight.knowledge.DistillEvent
import dev.insight.knowledge.DistillProposal
import dev.insight.knowledge.DriftFinding
import dev.insight.knowledge.DriftKind
import dev.insight.knowledge.KnowledgeOp
import dev.insight.knowledge.KnowledgeState
import dev.insight.knowledge.LedgerEntry
import dev.insight.knowledge.RetireEvidence
import dev.insight.knowledge.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class KnowledgeContentTest {
    private fun claim(
        id: String,
        area: String = "",
        status: ClaimStatus = ClaimStatus.Live,
        source: String? = null,
        text: String = "Text of $id.",
    ) = Claim(id, text, ClaimLevel.FILE, ClaimOrigin.GENERATED, area, emptyList(), status = status, source = source)

    private fun entry(
        verdict: Verdict,
        op: KnowledgeOp = KnowledgeOp.Confirm("c-1", emptyList()),
    ) = LedgerEntry(12, op, "worker:src", 0, verdict)

    private fun finding(
        startLine: Int,
        endLine: Int,
    ) = DriftFinding(
        DriftKind.STALE,
        "c-1",
        "flows/a.md",
        startLine,
        endLine,
        "The   importer\nvalidates input.",
        listOf(Anchor(AnchorKind.FILE, "src/A.kt")),
        "gone",
    )

    @Test fun `knowledge counts split claims by lifecycle`() {
        val claims =
            listOf(
                claim("c-1"),
                claim("c-2"),
                claim("c-3", status = ClaimStatus.Suspect("why")),
                claim("c-4", status = ClaimStatus.Retired("old", RetireEvidence.ByUser("n"))),
                claim("c-5", status = ClaimStatus.Superseded(listOf("c-1"))),
            )
        val counts = knowledgeCounts(KnowledgeState(claims.associateBy { it.id }))
        assertEquals(KnowledgeCounts(live = 2, suspect = 1, retired = 1, superseded = 1), counts)
        assertEquals(3, counts.active)
        assertEquals(5, counts.total)
        assertEquals(KnowledgeCounts(), knowledgeCounts(KnowledgeState.EMPTY))
    }

    @Test fun `fraction of done in total is clamped and absent without a total`() {
        assertNull(fractionOf(3, 0))
        assertNull(fractionOf(0, -1))
        assertEquals(0.25, fractionOf(1, 4)!!, 0.0)
        assertEquals(1.0, fractionOf(9, 4)!!, 0.0)
        assertEquals(0.0, fractionOf(-2, 4)!!, 0.0)
    }

    @Test fun `progress text shows the count only with a total`() {
        assertEquals("Syncing docs 3 / 10", progressText("Syncing docs", 3, 10))
        assertEquals("Syncing docs", progressText("Syncing docs", 3, 0))
    }

    @Test fun `fenced uses three backticks and trims trailing newlines`() {
        assertEquals("```\nabc\n```\n", fenced("abc\n\n"))
        assertEquals("```diff\n-a\n+b\n```\n", fenced("-a\n+b\n", "diff"))
    }

    @Test fun `fenced outgrows the longest backtick run inside`() {
        assertEquals("````\na ``` b\n````\n", fenced("a ``` b"))
        assertEquals("```\na `` b\n```\n", fenced("a `` b"))
        assertEquals("`````md\n```` x\n`````\n", fenced("```` x", "md"))
    }

    @Test fun `a finding is described by its kind, location and one line of text`() {
        assertEquals("Stale: flows/a.md:4-6 · The importer validates input.", describeFinding(finding(4, 6)))
        assertEquals("Stale: flows/a.md:4 · The importer validates input.", describeFinding(finding(4, 4)))
    }

    @Test fun `a started partition reports its position`() {
        assertEquals("Reading src/app (3 files, 2 of 5)", describeEvent(DistillEvent.PartitionStarted("src/app", 3, 1, 5)))
        assertEquals("Reading (project) (1 files, 1 of 1)", describeEvent(DistillEvent.PartitionStarted("", 1, 0, 1)))
    }

    @Test fun `a finished partition reports an error, a skip or its proposals`() {
        assertEquals("src failed: boom", describeEvent(DistillEvent.PartitionFinished("src", 0, error = "boom")))
        assertEquals("src failed: boom", describeEvent(DistillEvent.PartitionFinished("src", 0, skipped = true, error = "boom")))
        assertEquals("src unchanged, skipped", describeEvent(DistillEvent.PartitionFinished("src", 0, skipped = true)))
        assertEquals("(project): 4 proposals", describeEvent(DistillEvent.PartitionFinished("", 4)))
    }

    @Test fun `a long partition error is cut to one line`() {
        val text = describeEvent(DistillEvent.PartitionFinished("src", 0, error = "x\n".repeat(300)))!!
        assertEquals("src failed: ".length + 200, text.length)
        assertEquals('…', text.last())
    }

    @Test fun `submitted and rejected events describe their ledger entry`() {
        val accepted = entry(Verdict.Accepted())
        val rejected = entry(Verdict.Rejected("not allowed"))
        assertEquals("#12 worker:src · Confirm c-1", describeEvent(DistillEvent.Submitted(accepted)))
        assertEquals("#12 worker:src · Confirm c-1 — rejected: not allowed", describeEvent(DistillEvent.Rejected(rejected)))
    }

    @Test fun `warnings are prefixed and proposals add nothing`() {
        assertEquals("Warning: careful", describeEvent(DistillEvent.Warning("careful")))
        assertNotNull(describeEvent(DistillEvent.Warning("")))
        val proposal = DistillProposal.Confirm("worker:src", "c-1")
        assertNull(describeEvent(DistillEvent.Proposed("src", proposal)))
    }

    @Test fun `the root area titles the doc by the project and covers every claim`() {
        val claims =
            listOf(
                claim("c-1", "a", source = "flows/a.md"),
                claim("c-2", "b", source = "flows/b.md"),
                claim("c-3", "b", source = "flows/b.md"),
            )
        val target = docTargetFor("", claims, "My Project")
        assertEquals("My Project", target.title)
        assertEquals(setOf(""), target.areas)
        assertEquals("flows/b.md", target.existingPath)
    }

    @Test fun `an area is titled by its last segment with separators as spaces`() {
        val target = docTargetFor("src/diff-view_core/", emptyList(), "P")
        assertEquals("diff view core", target.title)
        assertEquals(setOf("src/diff-view_core/"), target.areas)
        assertNull(target.existingPath)
        assertEquals("flows/diff-view-core.md", target.docPath)
    }

    @Test fun `the existing doc is the Markdown source of most active claims in the area and below`() {
        val claims =
            listOf(
                claim("c-1", "src/a", source = "flows/x.md"),
                claim("c-2", "src/a/deep", source = "flows/y.MD"),
                claim("c-3", "src/a/deeper", source = "flows/y.MD"),
                claim("c-4", "src/a", source = "src/Notes.txt"),
                claim("c-5", "src/a", source = null),
                claim("c-6", "src/ab", source = "flows/z.md"),
                claim("c-7", "src/a", status = ClaimStatus.Retired("r", RetireEvidence.ByUser("n")), source = "flows/z.md"),
                claim("c-8", "other", source = "flows/o.md"),
            )
        assertEquals("flows/y.MD", docTargetFor("src/a", claims, "P").existingPath)
    }

    @Test fun `ties between source docs go to the first by name`() {
        val claims = listOf(claim("c-1", "a", source = "flows/b.md"), claim("c-2", "a", source = "flows/a.md"))
        assertEquals("flows/a.md", docTargetFor("a", claims, "P").existingPath)
    }

    @Test fun `suspect claims count for the existing doc`() {
        val claims = listOf(claim("c-1", "a", status = ClaimStatus.Suspect("s"), source = "flows/a.md"))
        assertEquals("flows/a.md", docTargetFor("a", claims, "P").existingPath)
    }
}
