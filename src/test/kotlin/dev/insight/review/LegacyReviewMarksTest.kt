package dev.insight.review

import dev.insight.model.reviewFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files

class LegacyReviewMarksTest {
    @get:Rule val temp = TemporaryFolder()

    private fun results(
        version: Int,
        slot: String,
        reviewed: String,
    ) = """{"version":$version,"fingerprint":"$slot","value":{"reviewed":$reviewed}}"""

    @Test fun `marked keys are returned per scope fingerprint`() {
        val directory = temp.newFolder("results").toPath()
        Files.writeString(directory.resolve("a.json"), results(2, "scope", """{"one":"true","two":"false","three":true}"""))
        Files.writeString(directory.resolve("b.json"), results(2, "unmarked", "{}"))
        Files.writeString(directory.resolve("c.json"), results(1, "old", """{"one":"true"}"""))
        Files.writeString(directory.resolve("d.json"), "not json {")
        Files.writeString(directory.resolve("e.tmp"), results(2, "temp", """{"one":"true"}"""))

        assertEquals(mapOf(reviewFingerprint("scope") to setOf("one")), readLegacyMarks(directory, 2))
    }

    @Test fun `a missing directory has no marks and a file in its place fails`() {
        assertEquals(emptyMap<String, Set<String>>(), readLegacyMarks(temp.root.toPath().resolve("missing"), 2))
        val file = temp.newFile("results").toPath()
        assertThrows(IOException::class.java) { readLegacyMarks(file, 2) }
    }
}
