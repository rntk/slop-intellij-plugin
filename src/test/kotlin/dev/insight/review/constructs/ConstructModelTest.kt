package dev.insight.review.constructs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConstructModelTest {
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
        val r1 = ConstructRange(10, 12, ConstructKind.TRY_CATCH, "try / catch", "try {")
        val r2 = ConstructRange(10, 12, ConstructKind.TRY_CATCH, "dup", "try {")
        val r3 = ConstructRange(10, 12, ConstructKind.THROW_RAISE, "throw", "throw e;")
        val r4 = ConstructRange(3, 3, ConstructKind.ASSERTION, "assert", "assert(ok)")

        val result = deduplicateAndSort(listOf(r1, r2, r3, r4))
        assertEquals(listOf(r4, r1, r3), result)
    }

    @Test
    fun `ConstructReport filtered prunes empty files and respects kind and changedOnly`() {
        val f1 =
            FileConstructs(
                path = "src/a/One.kt",
                absolutePath = "/p/src/a/One.kt",
                ranges =
                    listOf(
                        ConstructRange(5, 8, ConstructKind.TRY_CATCH, "try / catch", "try {", inDiff = false),
                        ConstructRange(12, 12, ConstructKind.THROW_RAISE, "throw", "throw x", inDiff = true),
                    ),
            )
        val f2 =
            FileConstructs(
                path = "src/b/Two.go",
                absolutePath = "/p/src/b/Two.go",
                ranges =
                    listOf(
                        ConstructRange(20, 22, ConstructKind.ERROR_CHECK, "if err != nil", "if err != nil {", inDiff = false),
                    ),
            )
        val report = ConstructReport(listOf(f1, f2), totalFilesScanned = 3, unsupportedFiles = 1)
        assertEquals(3, report.totalRanges)
        assertEquals(2, report.filesWithConstructs.size)

        val throwsOnly = report.filtered(kinds = setOf(ConstructKind.THROW_RAISE))
        assertEquals(1, throwsOnly.totalRanges)
        assertEquals(listOf("src/a/One.kt"), throwsOnly.filesWithConstructs.map { it.path })

        val changedOnly = report.filtered(changedOnly = true)
        assertEquals(1, changedOnly.totalRanges)
        assertEquals(
            12,
            changedOnly.filesWithConstructs
                .single()
                .ranges
                .single()
                .startLine,
        )

        val none = report.filtered(kinds = setOf(ConstructKind.PANIC_RECOVER), changedOnly = true)
        assertEquals(0, none.totalRanges)
        assertTrue(none.filesWithConstructs.isEmpty())
    }

    @Test
    fun `buildConstructTree compacts single-child directories`() {
        val f1 =
            FileConstructs(
                path = "src/main/kotlin/a/One.kt",
                absolutePath = "",
                ranges = listOf(ConstructRange(1, 1, ConstructKind.THROW_RAISE, "throw", "throw")),
            )
        val f2 =
            FileConstructs(
                path = "src/main/kotlin/b/Two.kt",
                absolutePath = "",
                ranges = listOf(ConstructRange(2, 2, ConstructKind.TRY_CATCH, "try", "try")),
            )
        val tree = buildConstructTree(listOf(f1, f2))
        assertEquals(1, tree.size)
        val rootDir = tree.single() as ConstructDirectoryNode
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
    fun `extractSnippet matches whole-file line splitting`() {
        fun reference(
            text: String,
            startLine: Int,
            endLine: Int,
            context: Int,
        ): ConstructSnippet {
            val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
            if (normalized.isEmpty()) return ConstructSnippet("", 1, 1, 1, 1)
            val raw = normalized.split('\n')
            val lines = if (normalized.endsWith('\n')) raw.dropLast(1) else raw
            val start = startLine.coerceIn(1, lines.size)
            val end = endLine.coerceIn(start, lines.size)
            val first = (start - context.coerceAtLeast(0)).coerceAtLeast(1)
            val last = (end + context.coerceAtLeast(0)).coerceAtMost(lines.size)
            return ConstructSnippet(lines.subList(first - 1, last).joinToString("\n"), first, last, start, end)
        }
        val sources =
            listOf(
                "",
                "\n",
                "\n\n",
                "a",
                "a\n",
                "a\n\nb\n\n",
                "a\r\nb\rc\r\n",
                (1..40).joinToString("\n") { "line $it" },
                (1..40).joinToString("\n") { "line $it" } + "\n",
            )
        for (source in sources) {
            for (start in -1..45) {
                for (end in listOf(start - 2, start, start + 1, start + 7, Int.MAX_VALUE)) {
                    for (context in listOf(-1, 0, 2, 5, 1000)) {
                        assertEquals(
                            "source=${source.take(12)} start=$start end=$end context=$context",
                            reference(source, start, end, context),
                            extractSnippet(source, start, end, context),
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `ConstructIgnore parses gitignore-style patterns, comments, and rejects invalid patterns`() {
        val ignore =
            ConstructIgnore.parse(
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

        assertTrue(ConstructIgnore.parse("# only comments\n\n   ").isEmpty)
        assertThrows(IllegalArgumentException::class.java) { ConstructIgnore.parse("src/../bad") }
        assertThrows(IllegalArgumentException::class.java) { ConstructIgnore.parse("src/[unclosed") }
    }

    @Test
    fun `ConstructReport filtered excludes ignored files and composes with kind and changedOnly`() {
        val prod =
            FileConstructs(
                path = "core/src/Main.kt",
                absolutePath = "/p/core/src/Main.kt",
                ranges =
                    listOf(
                        ConstructRange(5, 6, ConstructKind.TRY_CATCH, "try", "try {", inDiff = false),
                        ConstructRange(10, 10, ConstructKind.THROW_RAISE, "throw", "throw e", inDiff = true),
                    ),
            )
        val testFile =
            FileConstructs(
                path = "core/src/test/MainTest.kt",
                absolutePath = "/p/core/src/test/MainTest.kt",
                ranges = listOf(ConstructRange(8, 8, ConstructKind.THROW_RAISE, "throw", "throw e", inDiff = true)),
            )
        val ignoredModule =
            FileConstructs(
                path = "legacy-module/App.kt",
                absolutePath = "/p/legacy-module/App.kt",
                ranges = listOf(ConstructRange(12, 12, ConstructKind.TRY_CATCH, "try", "try {", inDiff = true)),
            )
        val report = ConstructReport(listOf(prod, testFile, ignoredModule), totalFilesScanned = 3, unsupportedFiles = 0)
        val ignore = ConstructIgnore.parse("test/\nlegacy-module/")

        val filtered = report.filtered(ignore = ignore)
        assertEquals(2, filtered.totalRanges)
        assertEquals(listOf("core/src/Main.kt"), filtered.filesWithConstructs.map { it.path })

        val filteredKindAndDiff =
            report.filtered(
                kinds = setOf(ConstructKind.THROW_RAISE),
                changedOnly = true,
                ignore = ignore,
            )
        assertEquals(1, filteredKindAndDiff.totalRanges)
        assertEquals(
            10,
            filteredKindAndDiff.filesWithConstructs
                .single()
                .ranges
                .single()
                .startLine,
        )
    }

    @Test
    fun `ConstructReport filtered keeps ranges of every selected kind`() {
        val a =
            FileConstructs(
                path = "src/A.kt",
                absolutePath = "/p/src/A.kt",
                ranges =
                    listOf(
                        ConstructRange(1, 3, ConstructKind.TRY_CATCH, "try", "try {"),
                        ConstructRange(5, 9, ConstructKind.LOOP, "for", "for (x in xs)"),
                        ConstructRange(11, 11, ConstructKind.RETURN, "return", "return x", inDiff = true),
                    ),
            )
        val b =
            FileConstructs(
                path = "src/B.kt",
                absolutePath = "/p/src/B.kt",
                ranges = listOf(ConstructRange(2, 2, ConstructKind.ASYNC_AWAIT, "await", "await job")),
            )
        val report = ConstructReport(listOf(a, b), totalFilesScanned = 2, unsupportedFiles = 0)

        val loopsAndReturns = report.filtered(kinds = setOf(ConstructKind.LOOP, ConstructKind.RETURN))
        assertEquals(
            listOf(ConstructKind.LOOP, ConstructKind.RETURN),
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

        val defaults = report.filtered(kinds = ConstructKind.DEFAULT_SELECTION)
        assertEquals(listOf("src/A.kt"), defaults.files.map { it.path })
        assertEquals(1, defaults.totalRanges)

        assertEquals(0, report.filtered(kinds = emptySet()).totalRanges)
        assertEquals(4, report.filtered(kinds = null).totalRanges)
    }
}
