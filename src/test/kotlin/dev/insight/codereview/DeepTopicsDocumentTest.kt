package dev.insight.codereview

import dev.insight.review.RadarSymbolKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeepTopicsDocumentTest {
    private val text = (1..40).joinToString("\n") { "line $it" }

    private fun atom(
        file: String,
        name: String,
        lines: IntRange,
    ) = DeepTopicSource(
        path = "$file#$name:${lines.first}",
        filePath = file,
        absolutePath = "/root/$file",
        qualifiedName = name,
        symbolKind = RadarSymbolKind.FUNCTION,
        lines = lines,
        fileText = text,
        text = "",
        symbolCounts = null,
        fingerprint = "$file$name",
    )

    @Test
    fun `files keep their atoms in source order whatever the topic order`() {
        val b = atom("A.kt", "b", 20..30)
        val a = atom("A.kt", "a", 3..10)
        val c = atom("B.kt", "c", 1..5)
        val document = deepTopicDocument(listOf(b, c, a), emptyMap(), depth = 1)

        assertEquals(listOf("A.kt", "B.kt"), document.files.map { it.filePath })
        assertEquals(listOf(a, b), document.files[0].atoms)
        assertEquals(text, document.files[0].text)
        assertEquals(a, document.files[0].atomAt(5))
        assertNull(document.files[0].atomAt(15))
    }

    @Test
    fun `adjacent atoms sharing a topic prefix form one card per level and a different topic breaks the run`() {
        val a = atom("A.kt", "a", 1..4)
        val b = atom("A.kt", "b", 6..9)
        val c = atom("A.kt", "c", 11..14)
        val d = atom("A.kt", "d", 16..20)
        val labels =
            mapOf(
                a.path to "Storage > Read",
                b.path to "Storage > Write",
                c.path to "UI > Render",
                d.path to "Storage > Read",
            )
        val document = deepTopicDocument(listOf(a, b, c, d), labels, depth = 2)

        val top = document.spans.filter { it.level == 0 }
        assertEquals(listOf(listOf("Storage"), listOf("UI"), listOf("Storage")), top.map { it.path })
        assertEquals(listOf(1..9, 11..14, 16..20), top.map { it.lines })
        val leaf = document.spans.filter { it.level == 1 }
        assertEquals(listOf("storage > read", "storage > write", "ui > render", "storage > read"), leaf.map { it.identity })
        assertEquals(setOf(a.path, d.path), document.atomsOf(1, "storage > read"))
        assertEquals(setOf(a.path, b.path, d.path), document.atomsOf(0, "storage"))
    }

    @Test
    fun `atoms awaiting a topic get placeholder cards only in the leaf column`() {
        val a = atom("A.kt", "a", 1..4)
        val b = atom("A.kt", "b", 6..9)
        val c = atom("A.kt", "c", 11..14)
        val document = deepTopicDocument(listOf(a, b, c), mapOf(b.path to "Storage > Read"), depth = 2)

        assertEquals(listOf(listOf("Storage")), document.spans.filter { it.level == 0 }.map { it.path })
        val leaf = document.spans.filter { it.level == 1 }
        assertEquals(listOf(null, listOf("Storage", "Read"), null), leaf.map { it.path })
        assertEquals(setOf(a.path, c.path), document.atomsOf(1, null))
    }
}
