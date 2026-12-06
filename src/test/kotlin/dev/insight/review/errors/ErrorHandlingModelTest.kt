package dev.insight.review.errors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorHandlingModelTest {
    @Test
    fun `LineMapper maps offsets across empty lines and CRLF`() {
        val text = "first\r\n\r\nthird line\nfourth"
        val mapper = LineMapper(text)
        assertEquals(1, mapper.line(0))
        assertEquals(1, mapper.line(5))
        assertEquals(2, mapper.line(7))
        assertEquals(3, mapper.line(text.indexOf("third")))
        assertEquals(4, mapper.line(text.indexOf("fourth")))
        assertEquals(4, mapper.line(text.length + 10))
    }

    @Test
    fun `deduplicateAndSort orders by line and kind while keeping distinct kinds on same span`() {
        val r1 = ErrorHandlingRange(10, 12, ErrorHandlingKind.TRY_CATCH, "try / catch", "try {")
        val r2 = ErrorHandlingRange(10, 12, ErrorHandlingKind.TRY_CATCH, "dup", "try {")
        val r3 = ErrorHandlingRange(10, 12, ErrorHandlingKind.THROW_RAISE, "throw", "throw e;")
        val r4 = ErrorHandlingRange(3, 3, ErrorHandlingKind.ASSERTION, "assert", "assert(ok)")

        val result = deduplicateAndSort(listOf(r1, r2, r3, r4))
        assertEquals(listOf(r4, r1, r3), result)
    }

    @Test
    fun `ErrorHandlingReport filtered prunes empty files and respects kind and changedOnly`() {
        val f1 =
            FileErrorHandling(
                path = "src/a/One.kt",
                absolutePath = "/p/src/a/One.kt",
                ranges =
                    listOf(
                        ErrorHandlingRange(5, 8, ErrorHandlingKind.TRY_CATCH, "try / catch", "try {", inDiff = false),
                        ErrorHandlingRange(12, 12, ErrorHandlingKind.THROW_RAISE, "throw", "throw x", inDiff = true),
                    ),
            )
        val f2 =
            FileErrorHandling(
                path = "src/b/Two.go",
                absolutePath = "/p/src/b/Two.go",
                ranges =
                    listOf(
                        ErrorHandlingRange(20, 22, ErrorHandlingKind.ERROR_CHECK, "if err != nil", "if err != nil {", inDiff = false),
                    ),
            )
        val report = ErrorHandlingReport(listOf(f1, f2), totalFilesScanned = 3, unsupportedFiles = 1)
        assertEquals(3, report.totalRanges)
        assertEquals(2, report.filesWithErrors.size)

        val throwsOnly = report.filtered(kinds = setOf(ErrorHandlingKind.THROW_RAISE))
        assertEquals(1, throwsOnly.totalRanges)
        assertEquals(listOf("src/a/One.kt"), throwsOnly.filesWithErrors.map { it.path })

        val changedOnly = report.filtered(changedOnly = true)
        assertEquals(1, changedOnly.totalRanges)
        assertEquals(
            12,
            changedOnly.filesWithErrors
                .single()
                .ranges
                .single()
                .startLine,
        )

        val none = report.filtered(kinds = setOf(ErrorHandlingKind.PANIC_RECOVER), changedOnly = true)
        assertEquals(0, none.totalRanges)
        assertTrue(none.filesWithErrors.isEmpty())
    }

    @Test
    fun `buildErrorHandlingTree compacts single-child directories`() {
        val f1 =
            FileErrorHandling(
                path = "src/main/kotlin/a/One.kt",
                absolutePath = "",
                ranges = listOf(ErrorHandlingRange(1, 1, ErrorHandlingKind.THROW_RAISE, "throw", "throw")),
            )
        val f2 =
            FileErrorHandling(
                path = "src/main/kotlin/b/Two.kt",
                absolutePath = "",
                ranges = listOf(ErrorHandlingRange(2, 2, ErrorHandlingKind.TRY_CATCH, "try", "try")),
            )
        val tree = buildErrorHandlingTree(listOf(f1, f2))
        assertEquals(1, tree.size)
        val rootDir = tree.single() as ErrorDirectoryNode
        assertEquals("src/main/kotlin", rootDir.label)
        assertEquals(2, rootDir.rangeCount)
        assertEquals(listOf("a", "b"), rootDir.children.map { it.label })
    }

    @Test
    fun `extractSnippet clamps context at start and end of file`() {
        val source = (1..12).joinToString("\n") { "line $it" } + "\n"
        val top = extractSnippet(source, startLine = 2, endLine = 3, contextLines = 5)
        assertEquals(1, top.firstLine)
        assertEquals(8, top.lastLine)
        assertEquals(2, top.highlightStartLine)
        assertEquals(3, top.highlightEndLine)
        assertTrue(top.text.startsWith("line 1\nline 2"))

        val bottom = extractSnippet(source, startLine = 10, endLine = 11, contextLines = 5)
        assertEquals(5, bottom.firstLine)
        assertEquals(12, bottom.lastLine)
        assertTrue(bottom.text.endsWith("line 12"))
    }

    @Test
    fun `ErrorHandlingIgnore parses gitignore-style patterns, comments, and rejects invalid patterns`() {
        val ignore =
            ErrorHandlingIgnore.parse(
                """
                # Ignore tests and legacy module
                test/
                *Test.kt, *.spec.ts

                legacy-module/
                **/__tests__/**
                src/test/**
                """.trimIndent(),
            )
        assertFalse(ignore.isEmpty)
        assertEquals(6, ignore.size)
        assertTrue(ignore.isIgnored("test/Foo.kt"))
        assertTrue(ignore.isIgnored("module-a/test/Bar.kt"))
        assertTrue(ignore.isIgnored("src/main/FooTest.kt"))
        assertTrue(ignore.isIgnored("web/Button.spec.ts"))
        assertTrue(ignore.isIgnored("legacy-module/src/Main.java"))
        assertTrue(ignore.isIgnored("packages/ui/__tests__/App.test.tsx"))
        assertTrue(ignore.isIgnored("src/test/kotlin/Helper.kt"))
        assertFalse(ignore.isIgnored("src/main/kotlin/App.kt"))

        assertTrue(ErrorHandlingIgnore.parse("# only comments\n\n   ").isEmpty)
        assertThrows(IllegalArgumentException::class.java) { ErrorHandlingIgnore.parse("src/../bad") }
        assertThrows(IllegalArgumentException::class.java) { ErrorHandlingIgnore.parse("src/[unclosed") }
    }

    @Test
    fun `ErrorHandlingReport filtered excludes ignored files and composes with kind and changedOnly`() {
        val prod =
            FileErrorHandling(
                path = "core/src/Main.kt",
                absolutePath = "/p/core/src/Main.kt",
                ranges =
                    listOf(
                        ErrorHandlingRange(5, 6, ErrorHandlingKind.TRY_CATCH, "try", "try {", inDiff = false),
                        ErrorHandlingRange(10, 10, ErrorHandlingKind.THROW_RAISE, "throw", "throw e", inDiff = true),
                    ),
            )
        val testFile =
            FileErrorHandling(
                path = "core/src/test/MainTest.kt",
                absolutePath = "/p/core/src/test/MainTest.kt",
                ranges = listOf(ErrorHandlingRange(8, 8, ErrorHandlingKind.THROW_RAISE, "throw", "throw e", inDiff = true)),
            )
        val ignoredModule =
            FileErrorHandling(
                path = "legacy-module/App.kt",
                absolutePath = "/p/legacy-module/App.kt",
                ranges = listOf(ErrorHandlingRange(12, 12, ErrorHandlingKind.TRY_CATCH, "try", "try {", inDiff = true)),
            )
        val report = ErrorHandlingReport(listOf(prod, testFile, ignoredModule), totalFilesScanned = 3, unsupportedFiles = 0)
        val ignore = ErrorHandlingIgnore.parse("test/\nlegacy-module/")

        val filtered = report.filtered(ignore = ignore)
        assertEquals(2, filtered.totalRanges)
        assertEquals(listOf("core/src/Main.kt"), filtered.filesWithErrors.map { it.path })

        val filteredKindAndDiff =
            report.filtered(
                kinds = setOf(ErrorHandlingKind.THROW_RAISE),
                changedOnly = true,
                ignore = ignore,
            )
        assertEquals(1, filteredKindAndDiff.totalRanges)
        assertEquals(
            10,
            filteredKindAndDiff.filesWithErrors
                .single()
                .ranges
                .single()
                .startLine,
        )
    }

    @Test
    fun `ErrorHandlingReport filtered keeps ranges of every selected kind`() {
        val a =
            FileErrorHandling(
                path = "src/A.kt",
                absolutePath = "/p/src/A.kt",
                ranges =
                    listOf(
                        ErrorHandlingRange(1, 3, ErrorHandlingKind.TRY_CATCH, "try", "try {"),
                        ErrorHandlingRange(5, 9, ErrorHandlingKind.LOOP, "for", "for (x in xs)"),
                        ErrorHandlingRange(11, 11, ErrorHandlingKind.RETURN, "return", "return x", inDiff = true),
                    ),
            )
        val b =
            FileErrorHandling(
                path = "src/B.kt",
                absolutePath = "/p/src/B.kt",
                ranges = listOf(ErrorHandlingRange(2, 2, ErrorHandlingKind.ASYNC_AWAIT, "await", "await job")),
            )
        val report = ErrorHandlingReport(listOf(a, b), totalFilesScanned = 2, unsupportedFiles = 0)

        val loopsAndReturns = report.filtered(kinds = setOf(ErrorHandlingKind.LOOP, ErrorHandlingKind.RETURN))
        assertEquals(
            listOf(ErrorHandlingKind.LOOP, ErrorHandlingKind.RETURN),
            loopsAndReturns.files
                .single()
                .ranges
                .map { it.kind },
        )

        val controlFlow = report.filtered(kinds = ConstructCategory.CONTROL_FLOW.kinds.toSet(), changedOnly = true)
        assertEquals(
            11,
            controlFlow.files
                .single()
                .ranges
                .single()
                .startLine,
        )

        val defaults = report.filtered(kinds = ErrorHandlingKind.DEFAULT_SELECTION)
        assertEquals(listOf("src/A.kt"), defaults.files.map { it.path })
        assertEquals(1, defaults.totalRanges)

        assertEquals(0, report.filtered(kinds = emptySet()).totalRanges)
        assertEquals(4, report.filtered(kinds = null).totalRanges)
    }
}
