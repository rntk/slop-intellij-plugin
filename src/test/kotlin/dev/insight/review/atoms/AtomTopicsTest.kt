package dev.insight.review.atoms

import com.google.gson.JsonParser
import dev.insight.llm.Completion
import dev.insight.model.ReviewFile
import dev.insight.prompts.Prompts
import dev.insight.review.ReviewDiskCache
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AtomTopicsTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test fun `a moved hunk keeps its topic and a changed group sees it in the vocabulary`() =
        runBlockingWithTimeout {
            val file = ReviewFile("src/Cache.kt", "/repo/src/Cache.kt", null, "modified", "", "revision")

            fun hunk(
                id: String,
                label: String,
                rows: IntRange,
                text: String,
            ) = ReviewAtom(id, file.path, AtomKind.HUNK, label, rows, text, header = text.substringBefore('\n'))
            val read = hunk("one", "read", 1..2, "@@ -1 +1 @@\n+read()")
            val moved = hunk("new-one", "read", 9..10, "@@ -9 +9 @@\n+read()")
            val oldWrite = hunk("two", "write", 11..12, "@@ -1 +1 @@\n+oldWrite()")
            val newWrite = hunk("two", "write", 11..12, "@@ -1 +1 @@\n+newWrite()")
            val flush = hunk("three", "flush", 13..14, "@@ -1 +1 @@\n+flush()")
            val unchanged = AtomUnit.of(listOf(moved))
            val oldGroup = AtomUnit.of(listOf(oldWrite, flush))
            val newGroup = AtomUnit.of(listOf(newWrite, flush))
            assertEquals(AtomUnit.of(listOf(read)).key, unchanged.key)
            assertNotEquals(oldGroup.key, newGroup.key)

            val topic = "Storage > Cache"
            val directory = temp.root.toPath()
            val cache = AtomTopicCache(ReviewDiskCache(directory), "diff")
            cache.save(unchanged.key, topic, 2)
            cache.save(oldGroup.key, "Storage > Legacy", 2)
            val reopened = AtomTopicCache(ReviewDiskCache(directory), "diff")
            val saved = reopened.load()
            assertEquals(emptyMap<String, String>(), AtomTopicCache(ReviewDiskCache(directory), "code").load())
            var calls = 0
            val workflow =
                AtomTopicWorkflow({ request ->
                    calls++
                    val input = JsonParser.parseString(request.messages.last().content).asJsonObject
                    assertEquals(file.path, input["path"].asString)
                    assertEquals(topic, input["file_topic"].asString)
                    assertEquals(listOf(topic), input.getAsJsonArray("existing_topics").map { it.asString })
                    assertEquals(listOf("write", "flush"), input.getAsJsonArray("atoms").map { it.asJsonObject["label"].asString })
                    Completion("""{"topic":"storage > cache"}""")
                }, Prompts.BUNDLED)
            val error =
                workflow.run(
                    listOf(file),
                    AtomSummaries(listOf(unchanged, newGroup)),
                    saved,
                    mapOf(file.path to topic),
                    save = { key, label -> reopened.save(key, label, 2) },
                )
            assertNull(error)
            assertEquals(1, calls)
            assertEquals(topic, AtomTopicCache(ReviewDiskCache(directory), "diff").load()[newGroup.key])
        }
}
