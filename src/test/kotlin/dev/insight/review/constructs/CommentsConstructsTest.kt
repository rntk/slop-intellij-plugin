package dev.insight.review.constructs

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.codeFile
import dev.insight.diff.ReviewFile
import dev.insight.testing.runBlockingWithTimeout

@Suppress("ktlint:standard:function-naming")
class CommentsConstructsTest : BasePlatformTestCase() {
    private fun scanCode(
        path: String,
        text: String,
    ): FileConstructs =
        runBlockingWithTimeout {
            ConstructAnalyzer(project).analyze(listOf(codeFile(path, text))).files.single()
        }

    private fun FileConstructs.comments(): List<ConstructRange> =
        ranges.filter { it.kind == ConstructKind.COMMENT || it.kind == ConstructKind.DOC_COMMENT }

    fun `test Java comments merge standalone lines and separate doc and block comments`() {
        val code =
            """
            package demo;

            /**
             * Service javadoc.
             */
            public class Service {
                // First standalone line
                // Second standalone line

                // After blank line
                /* Block comment */
                int count = 0; // trailing comment
                // Standalone after trailing
                int next = 1;
            }
            """.trimIndent() + "\n"

        val result = scanCode("src/demo/Service.java", code)
        assertNull(result.skippedReason)
        assertEquals(
            listOf(
                ConstructRange(3, 5, ConstructKind.DOC_COMMENT, "doc comment", "Service javadoc."),
                ConstructRange(7, 8, ConstructKind.COMMENT, "line comment", "First standalone line"),
                ConstructRange(10, 10, ConstructKind.COMMENT, "line comment", "After blank line"),
                ConstructRange(11, 11, ConstructKind.COMMENT, "block comment", "Block comment"),
                ConstructRange(12, 12, ConstructKind.COMMENT, "line comment", "trailing comment"),
                ConstructRange(13, 13, ConstructKind.COMMENT, "line comment", "Standalone after trailing"),
            ),
            result.comments(),
        )
    }

    fun `test Kotlin line block and KDoc comments`() {
        val code =
            """
            package demo

            /** KDoc summary. */
            fun work() {
                // Step 1
                // Step 2
                /* inline block */
            }
            """.trimIndent() + "\n"

        val result = scanCode("src/demo/Work.kt", code)
        assertNull(result.skippedReason)
        assertEquals(
            listOf(
                ConstructRange(3, 3, ConstructKind.DOC_COMMENT, "doc comment", "KDoc summary."),
                ConstructRange(5, 6, ConstructKind.COMMENT, "line comment", "Step 1"),
                ConstructRange(7, 7, ConstructKind.COMMENT, "block comment", "inline block"),
            ),
            result.comments(),
        )
    }

    fun `test Python hash comments and docstrings`() {
        val code =
            """
            ${"\"\"\""}Module docstring.${"\"\"\""}

            class Worker:
                ${"\"\"\""}Class docstring.${"\"\"\""}

                def run(self):
                    ${"\"\"\""}Function docstring.${"\"\"\""}
                    # Header line 1
                    # Header line 2
                    x = 1  # trailing hash
                    return x
            """.trimIndent() + "\n"

        val result = scanCode("src/worker.py", code)
        assertNull(result.skippedReason)
        assertEquals(
            listOf(
                ConstructRange(1, 1, ConstructKind.DOC_COMMENT, "docstring", "Module docstring."),
                ConstructRange(4, 4, ConstructKind.DOC_COMMENT, "docstring", "Class docstring."),
                ConstructRange(7, 7, ConstructKind.DOC_COMMENT, "docstring", "Function docstring."),
                ConstructRange(8, 9, ConstructKind.COMMENT, "line comment", "Header line 1"),
                ConstructRange(10, 10, ConstructKind.COMMENT, "line comment", "trailing hash"),
            ),
            result.comments(),
        )
    }

    fun `test JavaScript TypeScript line block and JSDoc comments`() {
        val code =
            """
            /**
             * Fetch item by id.
             */
            export function fetchItem(id: string) {
                // Validate id
                /* Fallback */
                return id;
            }
            """.trimIndent() + "\n"

        val result = scanCode("src/client.ts", code)
        assertNull(result.skippedReason)
        assertEquals(
            listOf(
                ConstructRange(1, 3, ConstructKind.DOC_COMMENT, "doc comment", "Fetch item by id."),
                ConstructRange(5, 5, ConstructKind.COMMENT, "line comment", "Validate id"),
                ConstructRange(6, 6, ConstructKind.COMMENT, "block comment", "Fallback"),
            ),
            result.comments(),
        )
    }

    fun `test Go line and block comments`() {
        val code =
            """
            package main

            // Line A
            // Line B
            /* Block C */
            func main() {}
            """.trimIndent() + "\n"

        val result = scanCode("cmd/main.go", code)
        assertNull(result.skippedReason)
        assertEquals(
            listOf(
                ConstructRange(3, 4, ConstructKind.COMMENT, "line comment", "Line A"),
                ConstructRange(5, 5, ConstructKind.COMMENT, "block comment", "Block C"),
            ),
            result.comments(),
        )
    }

    fun `test Rust line block and doc comments`() {
        val code =
            """
            /// Outer doc line 1
            /// Outer doc line 2
            fn compute() {
                // Regular note
                /* Block note */
            }
            """.trimIndent() + "\n"

        val result = scanCode("src/lib.rs", code)
        assertNull(result.skippedReason)
        assertEquals(
            listOf(
                ConstructRange(1, 2, ConstructKind.DOC_COMMENT, "doc comment", "Outer doc line 1"),
                ConstructRange(4, 4, ConstructKind.COMMENT, "line comment", "Regular note"),
                ConstructRange(5, 5, ConstructKind.COMMENT, "block comment", "Block note"),
            ),
            result.comments(),
        )
    }

    fun `test unsupported language still extracts comments and preserves unsupported status`() {
        val xml =
            """
            <!-- Root config -->
            <config>
                <!-- Nested item -->
                <item/>
            </config>
            """.trimIndent() + "\n"

        val report = runBlockingWithTimeout { ConstructAnalyzer(project).analyze(listOf(codeFile("config.xml", xml))) }
        assertEquals(1, report.unsupportedFiles)
        val result = report.files.single()
        assertEquals(ConstructAnalyzer.UNSUPPORTED_LANGUAGE_REASON, result.skippedReason)
        assertEquals(
            listOf(
                ConstructRange(1, 1, ConstructKind.COMMENT, "block comment", "Root config"),
                ConstructRange(3, 3, ConstructKind.COMMENT, "block comment", "Nested item"),
            ),
            result.comments(),
        )
    }

    fun `test Diff Review marks changed comments with inDiff`() {
        val before =
            """
            package demo;
            public class Diffed {
                // Existing comment
                void run() {}
            }
            """.trimIndent() + "\n"
        val after =
            """
            package demo;
            public class Diffed {
                // Existing comment
                // New TODO comment
                void run() {}
            }
            """.trimIndent() + "\n"
        val patch =
            """
            @@ -2,3 +2,4 @@
             public class Diffed {
                 // Existing comment
            +    // New TODO comment
                 void run() {}
             }
            """.trimIndent() + "\n"

        val reviewFile = ReviewFile("src/demo/Diffed.java", "/p/src/demo/Diffed.java", null, "modified", patch, "fp", before, after)
        val result = runBlockingWithTimeout { ConstructAnalyzer(project).analyze(listOf(reviewFile)) }.files.single()
        assertEquals(
            listOf(
                ConstructRange(
                    3,
                    3,
                    ConstructKind.COMMENT,
                    "line comment",
                    "Existing comment",
                    ConstructSide.AFTER,
                    inDiff = false,
                ),
                ConstructRange(
                    4,
                    4,
                    ConstructKind.COMMENT,
                    "line comment",
                    "New TODO comment",
                    ConstructSide.AFTER,
                    inDiff = true,
                ),
            ),
            result.comments(),
        )
    }
}
