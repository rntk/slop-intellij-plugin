package dev.insight.codereview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeatScopeModelTest {
    private fun heatFile(
        path: String,
        withBlock: Boolean = true,
    ): HeatFile {
        val block =
            if (withBlock) {
                HeatBlock(path, "/root/$path", "fn", null, 1..1, "fun fn() = 1")
            } else {
                null
            }
        return HeatFile(path, "/root/$path", "fun fn() = 1", listOfNotNull(block))
    }

    @Test
    fun `switching from A to B immediately blocks scoring and export, ignores late A, and accepts B`() {
        val model = HeatScopeModel()
        assertFalse(model.isLoading)
        assertFalse(model.canScore)
        assertFalse(model.canExport(hasHits = true))

        val filesA = listOf(codeFile("A.kt", "fun a() = 1"))
        val reqA = requireNotNull(model.begin(filesA, scopeLabel = "Scope A", scopeNotice = "Notice A"))
        assertTrue(model.isLoading)
        assertFalse(model.canScore)
        assertFalse(model.canExport(hasHits = true))

        val extractedA = listOf(heatFile("A.kt"))
        assertTrue(model.complete(reqA, extractedA))
        assertFalse(model.isLoading)
        assertEquals(extractedA, model.files)
        assertNull(model.placeholder)
        assertTrue(model.canScore)
        assertTrue(model.canExport(hasHits = true))
        assertFalse(model.canExport(hasHits = false))

        // Switch from A to B: old files clear, label/notice update immediately, scoring & export are blocked.
        val filesB = listOf(codeFile("B.kt", "fun b() = 2"))
        val reqB = requireNotNull(model.begin(filesB, scopeLabel = "Scope B", scopeNotice = "Notice B"))
        assertTrue(model.isLoading)
        assertTrue(model.files.isEmpty())
        assertEquals("Scope B", model.scopeLabel)
        assertEquals("Notice B", model.scopeNotice)
        assertEquals("Extracting PSI symbols…", model.placeholder)
        assertFalse(model.canScore)
        assertFalse(model.canExport(hasHits = true))

        // Late A completion or failure is ignored.
        assertFalse(model.complete(reqA, extractedA))
        assertFalse(model.fail(reqA, "late A error"))
        assertTrue(model.isLoading)
        assertTrue(model.files.isEmpty())
        assertFalse(model.canScore)
        assertFalse(model.canExport(hasHits = true))

        // B completion is accepted and re-enables scoring & export.
        val extractedB = listOf(heatFile("B.kt"))
        assertTrue(model.complete(reqB, extractedB))
        assertFalse(model.isLoading)
        assertEquals(extractedB, model.files)
        assertEquals("Scope B", model.scopeLabel)
        assertNull(model.placeholder)
        assertTrue(model.canScore)
        assertTrue(model.canExport(hasHits = true))
    }

    @Test
    fun `superseding in-flight A with B ignores late A completion and failure`() {
        val model = HeatScopeModel()
        val reqA = requireNotNull(model.begin(listOf(codeFile("A.kt", "a")), scopeLabel = "A"))
        val reqB = requireNotNull(model.begin(listOf(codeFile("B.kt", "b")), scopeLabel = "B"))

        assertFalse(model.complete(reqA, listOf(heatFile("A.kt"))))
        assertFalse(model.fail(reqA, "stale failure"))
        assertTrue(model.isLoading)

        val extractedB = listOf(heatFile("B.kt"))
        assertTrue(model.complete(reqB, extractedB))
        assertEquals(extractedB, model.files)
        assertEquals("B", model.scopeLabel)
    }

    @Test
    fun `unchanged scope updates label and notice without restarting extraction`() {
        val model = HeatScopeModel()
        val files = listOf(codeFile("A.kt", "fun a() = 1"))
        val req = requireNotNull(model.begin(files, scopeLabel = "Initial", scopeNotice = "Notice 1"))
        model.complete(req, listOf(heatFile("A.kt")))

        assertNull(model.begin(files, scopeLabel = "Renamed", scopeNotice = "Notice 2"))
        assertFalse(model.isLoading)
        assertEquals("Renamed", model.scopeLabel)
        assertEquals("Notice 2", model.scopeNotice)
        assertEquals(1, model.files.size)
        assertTrue(model.canScore)
    }

    @Test
    fun `fail, setError, and abandon clear state and allow retrying the same scope`() {
        val model = HeatScopeModel()
        val files = listOf(codeFile("A.kt", "fun a() = 1"))

        val failedReq = requireNotNull(model.begin(files, scopeLabel = "A"))
        assertTrue(model.fail(failedReq, "boom"))
        assertFalse(model.isLoading)
        assertTrue(model.files.isEmpty())
        assertEquals("boom", model.placeholder)
        assertFalse(model.canScore)
        assertFalse(model.canExport(hasHits = true))

        // Retrying the same scope after failure returns a new request.
        val abandonedReq = requireNotNull(model.begin(files, scopeLabel = "A"))
        assertTrue(model.abandon())
        assertFalse(model.abandon())
        assertFalse(model.isLoading)
        assertFalse(model.complete(abandonedReq, listOf(heatFile("A.kt"))))

        val retryReq = requireNotNull(model.begin(files, scopeLabel = "A"))
        assertNotNull(retryReq)
        assertTrue(model.complete(retryReq, listOf(heatFile("A.kt"))))
        assertTrue(model.canScore)

        model.setError("fatal")
        assertTrue(model.files.isEmpty())
        assertEquals("fatal", model.placeholder)
        assertFalse(model.canScore)
        assertNotNull(model.begin(files, scopeLabel = "A"))
    }
}
