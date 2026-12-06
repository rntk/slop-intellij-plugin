package dev.insight.review.ui

import dev.insight.codereview.CodeFile
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.buildSummaryTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TopicLinkTreeTest {
    private val files = listOf("src/a.kt", "src/b.kt", "docs/readme.md").map { CodeFile(it, "/repo/$it", "x\n") }

    private fun card(): TopicsCard {
        val tree = buildSummaryTree(files)
        val summaries =
            ReviewSummaries(
                tree,
                tree.nodes
                    .filter { it.path != "docs/readme.md" }
                    .associate { it.id to "Summary for ${it.path.ifEmpty { "root" }}" },
            )
        var topics = ReviewTopics(files)
        topics = topics.assign("src/a.kt", "Core > Engine")
        topics = topics.assign("src/b.kt", "Core > Engine")
        topics = topics.assign("docs/readme.md", "Docs > Guide")
        return TopicsCard(topics, summaries, canRun = true)
    }

    private fun SummaryLinkNode.find(key: String): SummaryLinkNode? =
        if (this.key == key) this else children.firstNotNullOfOrNull { it.find(key) }

    @Test fun `topics read as their name over their summary and unfold to subtopics and files`() {
        val root = topicLinkTree(card().reading)
        assertEquals("All topics", root.heading)
        assertEquals(listOf("Core", "Docs"), root.children.map { it.heading })
        val core = root.children.first()
        assertEquals(listOf("Engine"), core.children.map { it.heading })
        val engine = core.children.single()
        // The topic covers exactly the files of src, so it reads that folder's summary.
        assertEquals("Summary for src", engine.text)
        assertEquals(listOf("topic-tree/file:src/a.kt", "topic-tree/file:src/b.kt"), engine.children.map { it.key })
        val a = engine.children.first()
        assertTrue(a.file)
        assertEquals("a.kt", a.heading)
        assertEquals("Summary for src/a.kt", a.text)
    }

    @Test fun `a file without a summary shows its name, and hidden files take their empty topics along`() {
        val reading = card().reading
        val readme = topicLinkTree(reading).find("topic-tree/file:docs/readme.md")!!
        assertEquals("readme.md", readme.text)
        assertEquals("", readme.heading)

        val filtered = topicLinkTree(reading) { node -> node.files.any { it.startsWith("src/") } }
        assertEquals(listOf("Core"), filtered.children.map { it.heading })
    }
}
