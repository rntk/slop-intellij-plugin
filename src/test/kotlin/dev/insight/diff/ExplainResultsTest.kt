package dev.insight.diff

import dev.insight.review.ExplainResults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExplainResultsTest {
    @Test fun `a run shows progress under its heading, then its answer`() {
        val results = ExplainResults()
        assertNull(results.result)
        results.start("Explain src/app", 1)
        assertTrue(results.running)
        assertEquals("Explain src/app", results.result!!.heading)
        results.finish("The cache avoids repeated reads.")
        assertFalse(results.running)
        assertEquals("Explain src/app", results.result!!.heading)
        assertEquals("The cache avoids repeated reads.", results.result!!.text)
    }

    @Test fun `a new run replaces the previous answer`() {
        val results = ExplainResults()
        results.start("Explain src/app", 1)
        results.finish("First answer")
        results.start("Explain src/db", 1)
        assertTrue(results.running)
        results.finish("Second answer")
        assertEquals("Explain src/db", results.result!!.heading)
        assertEquals("Second answer", results.result!!.text)
    }

    @Test fun `an empty answer leaves a visible explanation instead of a blank result`() {
        val results = ExplainResults()
        results.start("Explain", 1)
        results.finish("")
        assertTrue(results.result!!.text.contains("No explanation was returned"))
        assertFalse(results.running)
    }

    @Test fun `a finished result is stale once the review moved past its revision`() {
        val results = ExplainResults()
        results.start("Explain", 3)
        assertFalse(results.resultAt(4)!!.stale)
        results.finish("Answer")
        assertFalse(results.resultAt(3)!!.stale)
        assertTrue(results.resultAt(4)!!.stale)
        assertEquals("Answer", results.resultAt(4)!!.text)
    }

    @Test fun `finishing without a started run shows nothing`() {
        val results = ExplainResults()
        results.finish("Orphan answer")
        assertNull(results.result)
    }
}
