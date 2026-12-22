package dev.insight.review.constructs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConstructSearchTest {
    private val catchRange = ConstructRange(2, 4, ConstructKind.TRY_CATCH, "catch IOException", "try {")
    private val throwRange = ConstructRange(6, 6, ConstructKind.THROW_RAISE, "throw", "throw IllegalStateException(msg)")
    private val file = FileConstructs("src/main/Loader.kt", "/p/src/main/Loader.kt", listOf(catchRange, throwRange))
    private val testFile =
        FileConstructs(
            "src/test/LoaderTest.kt",
            "/p/src/test/LoaderTest.kt",
            listOf(ConstructRange(1, 1, ConstructKind.THROW_RAISE, "throw", "throw AssertionError()")),
        )
    private val source = "fun load() {\n  try {\n    read()\n  } catch (e: IOException) { log(e) }\n\n  throw IllegalStateException(msg)\n}"

    @Test
    fun `empty query or no fields matches everything`() {
        assertTrue(ConstructSearch.NONE.isEmpty)
        assertTrue(ConstructSearch("  - ").isEmpty)
        assertTrue(ConstructSearch("catch", emptySet()).isEmpty)
        assertTrue(ConstructSearch("").matches(file, catchRange))
    }

    @Test
    fun `default fields search construct, code line, and path fuzzily`() {
        assertTrue(ConstructSearch("ioexc").matches(file, catchRange))
        assertTrue("Kind label", ConstructSearch("try catch").matches(file, catchRange))
        assertTrue("Letters in order", ConstructSearch("illst").matches(file, throwRange))
        assertTrue("Path", ConstructSearch("loader main").matches(file, throwRange))
        assertFalse("Every word must match", ConstructSearch("throw ioexception").matches(file, throwRange))
        assertFalse("Source is opt-in", ConstructSearch("log").matches(file, catchRange, SearchSource(source)))
    }

    @Test
    fun `fields restrict where the search looks`() {
        val pathOnly = setOf(ConstructSearchField.PATH)
        assertTrue(ConstructSearch("loader", pathOnly).matches(file, catchRange))
        assertFalse(ConstructSearch("catch", pathOnly).matches(file, catchRange))

        val sourceOnly = setOf(ConstructSearchField.SOURCE)
        assertTrue(ConstructSearch("read log", sourceOnly).matches(file, catchRange, SearchSource(source)))
        assertFalse("Lines outside the range", ConstructSearch("illegal", sourceOnly).matches(file, catchRange, SearchSource(source)))
        assertFalse("No source text", ConstructSearch("read", sourceOnly).matches(file, catchRange, null))
    }

    @Test
    fun `minus words exclude occurrences`() {
        assertTrue(ConstructSearch("throw").matches(testFile, testFile.ranges.single()))
        assertFalse(ConstructSearch("throw -test").matches(testFile, testFile.ranges.single()))
        assertTrue(ConstructSearch("throw -test").matches(file, throwRange))
        assertTrue("Only exclusions keep the rest", ConstructSearch("-test").matches(file, catchRange))
    }

    @Test
    fun `report filtered applies the search with source text per file side`() {
        val report = ConstructReport(listOf(file, testFile), totalFilesScanned = 2, unsupportedFiles = 0)
        val requested = mutableListOf<String>()
        val sources = { path: String, _: ConstructSide ->
            requested += path
            source.takeIf { path == file.path }
        }

        val byCode = report.filtered(search = ConstructSearch("throw -test"), sourceText = sources)
        assertEquals(listOf(file.path), byCode.files.map { it.path })
        assertEquals(listOf(throwRange), byCode.files.single().ranges)
        assertTrue("Source is not read unless searched", requested.isEmpty())

        val bySource =
            report.filtered(
                search = ConstructSearch("read", setOf(ConstructSearchField.SOURCE)),
                sourceText = sources,
            )
        assertEquals(listOf(catchRange), bySource.files.single().ranges)
        assertEquals("Source read once per file side", listOf(file.path, testFile.path), requested)
    }

    @Test
    fun `search source slices trimmed lines across line separators`() {
        val mixed = SearchSource("  a  \r\nb\rc\n\n  d")
        assertEquals(5, mixed.lineCount)
        assertEquals("a\nb\nc\n\nd", StringBuilder().also { mixed.appendTrimmedLines(it, 0, 5) }.toString())
        assertEquals("b\nc", StringBuilder().also { mixed.appendTrimmedLines(it, 1, 3) }.toString())
        assertEquals("Clamped", "d", StringBuilder().also { mixed.appendTrimmedLines(it, 4, 99) }.toString())
        assertEquals("", StringBuilder().also { mixed.appendTrimmedLines(it, 7, 9) }.toString())
        assertEquals(1, SearchSource("").lineCount)
        assertEquals(2, SearchSource("x\n").lineCount)
    }
}
