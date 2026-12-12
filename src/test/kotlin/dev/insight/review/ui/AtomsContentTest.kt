package dev.insight.review.ui

import dev.insight.diff.ReviewFile
import dev.insight.review.AtomGrouping
import dev.insight.review.AtomScope
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.ReviewTopics
import dev.insight.review.atoms.AtomSummaries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomsContentTest {
    private val fileA = ReviewFile("a.kt", "/repo/a.kt", null, "modified", "", "one")
    private val fileB = ReviewFile("b.kt", "/repo/b.kt", null, "modified", "", "two")
    private val files = listOf(fileA, fileB)
    private val topics = ReviewTopics(files, mapOf(fileA.path to "Core > Input"))
    private val card = AtomsContent(files, null, topics)

    @Test
    fun `run status and equivalent file and topic snapshots leave the document current`() {
        val equivalentFiles = listOf(fileA.copy(), fileB.copy())
        val next =
            card.copy(
                files = equivalentFiles,
                topics = ReviewTopics(equivalentFiles, mapOf(fileA.path to "Core > Input")),
                running = true,
                progress = "Generating",
                message = "Starting",
                canRun = false,
                allFilesCovered = false,
            )

        assertFalse(card.changesDocument(next))
    }

    @Test
    fun `file revisions, topic labels, grouping and scope change the document`() {
        assertTrue(card.changesDocument(card.copy(files = listOf(fileA, fileB.copy(fingerprint = "changed")))))
        assertTrue(card.changesDocument(card.copy(files = listOf(fileB, fileA))))
        assertTrue(card.changesDocument(card.copy(topics = topics.copy(labels = mapOf(fileA.path to "Core > Output")))))
        assertTrue(card.changesDocument(card.copy(grouping = AtomGrouping.GROUPING)))
        assertTrue(card.changesDocument(card.copy(groupingChoice = true)))
        assertTrue(card.changesDocument(card.copy(scope = AtomScope(fileA.path, setOf(fileA.path)))))
    }

    @Test
    fun `new summary snapshots change the document`() {
        val summaries = ReviewSummaries(ReviewSummaryTree(emptyList()))

        assertTrue(card.changesDocument(card.copy(summaries = AtomSummaries(emptyList()))))
        assertTrue(card.changesDocument(card.copy(reviewSummaries = summaries)))
        assertTrue(card.changesDocument(card.copy(topicSummaries = summaries)))
        assertFalse(card.copy(reviewSummaries = summaries).changesDocument(card.copy(reviewSummaries = summaries)))
    }

    @Test
    fun `atom topics are offered beside topics, and grouping only where chosen`() {
        assertEquals(listOf(AtomGrouping.TOPICS, AtomGrouping.ATOM_TOPICS), card.groupings)
        assertEquals(AtomGrouping.entries, card.copy(groupingChoice = true).groupings)
        assertTrue(card.changesDocument(card.copy(grouping = AtomGrouping.ATOM_TOPICS)))
    }
}
