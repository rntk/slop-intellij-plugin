package dev.insight.chat

import dev.insight.agent.TraceDocument
import dev.insight.agent.TraceKey
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileTraceContextTest {
    private fun document(
        kind: String,
        text: String = "a\nb\n",
    ) = TraceDocument(TraceKey("src/A.kt", kind), text)

    @Test
    fun wholeFilesOfTheProjectOfferContext() {
        assertTrue(traceDocumentHasContext(document("Source")))
        assertTrue(traceDocumentHasContext(document("Project 2")))
    }

    @Test
    fun excerptsDiffsAndUnreadableFilesDoNot() {
        assertFalse(traceDocumentHasContext(document("Diff")))
        assertFalse(traceDocumentHasContext(document("Before")))
        assertFalse(traceDocumentHasContext(document("After")))
        assertFalse(traceDocumentHasContext(document("Unavailable", "")))
        assertFalse(traceDocumentHasContext(document("Source", "")))
    }
}
