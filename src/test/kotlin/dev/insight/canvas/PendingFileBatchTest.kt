package dev.insight.canvas

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class PendingFileBatchTest {
    private val root = card("root", null, "Root.kt")
    private val built = mutableListOf<Pair<String, String>>()

    private fun card(
        id: String,
        parentId: String?,
        path: String,
    ) = CanvasCard(id, parentId, CardKind.ATTACHMENT, CardAnchor(0, 0, 0), null, path, 0, "")

    private fun source(path: String) = CanvasSource("", emptyList(), 0, path, null)

    private fun batch(
        entries: List<CanvasPendingFile>,
        missing: Set<String> = emptySet(),
        failing: Set<String> = emptySet(),
    ) = PendingFileBatch(
        PendingSnapshot(
            entries,
            entries.associate { it.filePath to it.parentPath },
            setOf("Open.kt"),
            mapOf("Root.kt" to (root to null)),
            root to null,
        ),
        normalizePath = { it },
        find = { path -> path.takeIf { it !in missing } },
        build = { entry, path, parent ->
            if (path in failing) {
                PendingCard.Retry("busy")
            } else {
                built += path to parent.first.id
                PendingCard.Built(card(entry.filePath, parent.first.id, path), source(path))
            }
        },
    )

    @Test fun `files hang under the nearest ancestor that was built, else under the root`() {
        val progress = mutableListOf<Pair<Int, Int>>()
        val batch =
            batch(
                listOf(
                    CanvasPendingFile("A.kt", parentPath = "Root.kt"),
                    CanvasPendingFile("Gone.kt", parentPath = "A.kt"),
                    CanvasPendingFile("B.kt", parentPath = "Gone.kt"),
                    CanvasPendingFile("C.kt", parentPath = "C.kt"),
                    CanvasPendingFile("Open.kt"),
                ),
                missing = setOf("Gone.kt"),
            )

        runBlocking { batch.run { done, total -> progress += done to total } }

        assertEquals(listOf("A.kt" to "root", "B.kt" to "A.kt", "C.kt" to "root"), built)
        assertEquals(listOf("Gone.kt"), batch.unavailable)
        assertEquals(5, batch.consumed.size)
        assertEquals(listOf("A.kt", "B.kt", "C.kt"), batch.sources.keys.toList())
        assertEquals((1..5).map { it to 5 }, progress)
        assertNull(batch.retryableError)
    }

    @Test fun `a failed analysis keeps that file and the rest pending`() {
        val entries = listOf("A.kt", "B.kt", "C.kt").map { CanvasPendingFile(it) }
        val batch = batch(entries, failing = setOf("B.kt"))

        runBlocking { batch.run { _, _ -> } }

        assertEquals("busy", batch.retryableError)
        assertEquals(setOf(entries[0]), batch.consumed)
        assertEquals(listOf("A.kt"), batch.cards.map { it.filePath })
    }

    @Test fun `cancellation stops before the next file`() {
        val batch = batch(listOf("A.kt", "B.kt").map { CanvasPendingFile(it) })

        assertThrows(CancellationException::class.java) {
            runBlocking { batch.run { done, _ -> if (done == 2) throw CancellationException() } }
        }
        assertEquals(listOf("A.kt" to "root"), built)
    }
}
