package dev.insight.codereview

import dev.insight.model.CodeFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepTopicsStateTest {
    private fun extraction(vararg files: CodeFile): DeepTopicExtraction {
        val extractions = files.map { deepTopicExtraction(it, outline = null, null, null) }
        return DeepTopicExtraction(
            extractions.flatMap { it.units },
            extractions.flatMap { it.fileUnits.entries }.associate { it.key to it.value },
            emptySet(),
        )
    }

    private fun DeepTopicsState.extracted(extraction: DeepTopicExtraction) = extracted(extraction, true, emptyMap(), emptyMap())

    private fun entry(topic: String) = DeepTopicEntry("name", null, "hash", topic, "Saved reason.")

    private val fileA = CodeFile("A.txt", "/root/A.txt", "alpha\nbeta")
    private val fileB = CodeFile("B.txt", "/root/B.txt", "gamma\ndelta")

    @Test
    fun `an extraction keeps the labels and reasons of unchanged atoms only`() {
        val first = DeepTopicsState().extracted(extraction(fileA, fileB))
        val labelled =
            first.units.all.fold(first) { state, unit -> state.classified(unit.path, "Storage > Loading", "Loads ${unit.filePath}.") }

        val next = labelled.extracted(extraction(fileA, CodeFile("B.txt", "/root/B.txt", "changed\ntext")))

        val kept =
            next.units.all
                .filter { it.filePath == "A.txt" }
                .map { it.path }
                .toSet()
        assertTrue(kept.isNotEmpty())
        assertEquals(kept, next.topics!!.labels.keys)
        assertEquals(kept, next.reasons.keys)
        // The earlier value is unchanged.
        assertEquals(labelled.units.all.size, labelled.reasons.size)
    }

    @Test
    fun `saved topics fill unlabelled atoms`() {
        val extraction = extraction(fileA)
        val path = extraction.units.first().path

        val state = DeepTopicsState().extracted(extraction, true, mapOf(path to entry("Storage > Loading")), emptyMap())

        assertEquals("Storage > Loading", state.topics!!.labels[path])
        assertEquals("Saved reason.", state.reasons[path])
    }

    @Test
    fun `an invalid topic keeps the known ones`() {
        val state = DeepTopicsState().extracted(extraction(fileA))
        val path =
            state.units.all
                .first()
                .path

        assertSame(state.topics, state.classified(path, "", null).topics)
        assertSame(state.topics, state.classified("unknown", "Storage > Loading", null).topics)
        assertNull(DeepTopicsState().classified(path, "Storage > Loading", null).topics)
    }

    @Test
    fun `only a whole file scope has whole files`() {
        assertEquals(setOf("/root/A.txt"), DeepTopicUnits(extraction(fileA), wholeFileScope = true).wholeFiles)
        assertTrue(DeepTopicUnits(extraction(fileA), wholeFileScope = false).wholeFiles.isEmpty())
    }
}
