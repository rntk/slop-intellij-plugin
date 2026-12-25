package dev.insight.review

import dev.insight.model.SummaryKind
import dev.insight.review.SummarySource.Claim
import org.junit.Assert.assertEquals
import org.junit.Test

/** How claims move when a summary is rewritten for a tree that groups the same files differently. */
class SummaryRetargetTest {
    private fun node(
        id: Int,
        kind: SummaryKind,
        files: List<String>,
        children: List<Int> = emptyList(),
    ) = SummaryNode(
        id = id,
        kind = kind,
        path = if (kind == SummaryKind.FILE) files.single() else "node$id",
        label = "node$id",
        parent = null,
        children = children,
        files = files,
        key = "key$id",
        identity = "identity$id",
    )

    private fun cites(vararg sources: SummarySource) = Summary(listOf(SummarySegment("Text.", sources.toList())))

    /** root → [directory → [a, b]] */
    private val nested =
        ReviewSummaryTree(
            listOf(
                node(0, SummaryKind.ROOT, listOf("a", "b"), listOf(1)),
                node(1, SummaryKind.DIRECTORY, listOf("a", "b"), listOf(2, 3)),
                node(2, SummaryKind.FILE, listOf("a")),
                node(3, SummaryKind.FILE, listOf("b")),
            ),
        )

    /** root → [a, b] */
    private val flat =
        ReviewSummaryTree(
            listOf(
                node(0, SummaryKind.ROOT, listOf("a", "b"), listOf(1, 2)),
                node(1, SummaryKind.FILE, listOf("a")),
                node(2, SummaryKind.FILE, listOf("b")),
            ),
        )

    private fun flattened(from: ReviewSummaries?) =
        retarget(cites(Claim(0, 0)), nested, nested.nodes[0], flat, flat.nodes[0], fromSummaries = from).segments.single().sources

    @Test fun `a claim of a regrouped folder follows its citations down to the file`() {
        val from = ReviewSummaries(nested, mapOf(1 to cites(Claim(1, 0)), 3 to Summary.plain("B.")))

        assertEquals(listOf(Claim(1, 0)), flattened(from))
    }

    @Test fun `an uncited claim of a regrouped folder expands to the claims of every file beneath`() {
        val from = ReviewSummaries(nested, mapOf(1 to cites(), 2 to Summary.plain("A."), 3 to Summary.plain("B.")))

        assertEquals(listOf(Claim(0, 0), Claim(1, 0)), flattened(from))
    }

    @Test fun `a regrouped claim is dropped without the old summaries to expand it`() {
        assertEquals(emptyList<SummarySource>(), flattened(null))
    }

    /** root → [group → [b, a]], so a file claim must move to the group that now holds the file. */
    private val grouped =
        ReviewSummaryTree(
            listOf(
                node(0, SummaryKind.ROOT, listOf("a", "b"), listOf(1)),
                node(1, SummaryKind.DIRECTORY, listOf("b", "a"), listOf(2, 3)),
                node(2, SummaryKind.FILE, listOf("b")),
                node(3, SummaryKind.FILE, listOf("a")),
            ),
        )

    private val groupSummary =
        Summary(
            listOf(
                SummarySegment("About b. ", listOf(Claim(0, 0))),
                SummarySegment("About a.", listOf(Claim(1, 0))),
            ),
        )

    private fun regrouped(
        claim: Claim,
        to: ReviewSummaries?,
    ) = retarget(cites(claim), flat, flat.nodes[0], grouped, grouped.nodes[0], toSummaries = to).segments.single().sources

    @Test fun `a file claim moves to the group claims that cite it`() {
        val to = ReviewSummaries(grouped, mapOf(1 to groupSummary))

        assertEquals(listOf(Claim(0, 1)), regrouped(Claim(0, 0), to))
    }

    @Test fun `a file claim no group claim cites moves to all of the group's claims`() {
        val to = ReviewSummaries(grouped, mapOf(1 to groupSummary))

        assertEquals(listOf(Claim(0, 0), Claim(0, 1)), regrouped(Claim(0, 5), to))
    }

    @Test fun `a file claim is dropped while the new group has no summaries`() {
        assertEquals(emptyList<SummarySource>(), regrouped(Claim(0, 0), null))
    }

    @Test fun `rows and a summary retargeted onto its own node are unchanged`() {
        val summary = cites(SummarySource.Rows(1, 2), Claim(0, 0))

        assertEquals(summary, retarget(summary, nested, nested.nodes[0], nested, nested.nodes[0]))
        assertEquals(
            listOf(SummarySource.Rows(1, 2)),
            retarget(summary, nested, nested.nodes[0], flat, flat.nodes[0]).segments.single().sources,
        )
    }
}
