package dev.insight.review.ui

import dev.insight.model.ReviewFile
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
    private val content = AtomsContent(files, null, topics)

    @Test
    fun `run status and equivalent file and topic snapshots leave the document current`() {
        val equivalentFiles = listOf(fileA.copy(), fileB.copy())
        val next =
            content.copy(
                files = equivalentFiles,
                topics = ReviewTopics(equivalentFiles, mapOf(fileA.path to "Core > Input")),
                running = true,
                progress = "Generating",
                message = "Starting",
                canRun = false,
                allFilesCovered = false,
            )

        assertFalse(content.changesDocument(next))
    }

    @Test
    fun `file revisions, topic labels, atom topics, grouping and scope change the document`() {
        assertTrue(content.changesDocument(content.copy(files = listOf(fileA, fileB.copy(fingerprint = "changed")))))
        assertTrue(content.changesDocument(content.copy(files = listOf(fileB, fileA))))
        assertTrue(content.changesDocument(content.copy(topics = topics.copy(labels = mapOf(fileA.path to "Core > Output")))))
        assertTrue(content.changesDocument(content.copy(grouping = AtomGrouping.GROUPING)))
        assertTrue(content.changesDocument(content.copy(groupingChoice = true)))
        assertTrue(content.changesDocument(content.copy(scope = AtomScope(fileA.path, setOf(fileA.path)))))
        assertTrue(content.changesDocument(content.copy(grouping = AtomGrouping.ATOM_TOPICS)))
        assertTrue(content.changesDocument(content.copy(atomTopics = mapOf("unit" to "Core > Input"))))
    }

    @Test
    fun `new summary snapshots change the document`() {
        val summaries = ReviewSummaries(ReviewSummaryTree(emptyList()))

        assertTrue(content.changesDocument(content.copy(summaries = AtomSummaries(emptyList()))))
        assertTrue(content.changesDocument(content.copy(reviewSummaries = summaries)))
        assertTrue(content.changesDocument(content.copy(topicSummaries = summaries)))
        assertFalse(content.copy(reviewSummaries = summaries).changesDocument(content.copy(reviewSummaries = summaries)))
    }

    @Test
    fun `atom topics are offered beside topics, and grouping only where chosen`() {
        assertEquals(listOf(AtomGrouping.TOPICS, AtomGrouping.ATOM_TOPICS), content.groupings)
        assertEquals(AtomGrouping.entries, content.copy(groupingChoice = true).groupings)
    }
}
