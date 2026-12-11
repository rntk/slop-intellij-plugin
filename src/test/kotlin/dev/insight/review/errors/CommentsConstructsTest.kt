package dev.insight.review.errors

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.codeFile
import dev.insight.diff.ReviewFile
import dev.insight.testing.runBlockingWithTimeout

@Suppress("ktlint:standard:function-naming")
class CommentsConstructsTest : BasePlatformTestCase() {
    private fun scanCode(
        path: String,
        text: String,
    ): FileErrorHandling =
        runBlockingWithTimeout {
            ErrorHandlingAnalyzer(project).analyze(listOf(codeFile(path, text))).files.single()
        }

    private fun FileErrorHandling.comments(): List<ErrorHandlingRange> =
        ranges.filter { it.kind == ErrorHandlingKind.COMMENT || it.kind == ErrorHandlingKind.DOC_COMMENT }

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
                ErrorHandlingRange(3, 5, ErrorHandlingKind.DOC_COMMENT, "doc comment", "Service javadoc."),
                ErrorHandlingRange(7, 8, ErrorHandlingKind.COMMENT, "line comment", "First standalone line"),
                ErrorHandlingRange(10, 10, ErrorHandlingKind.COMMENT, "line comment", "After blank line"),
                ErrorHandlingRange(11, 11, ErrorHandlingKind.COMMENT, "block comment", "Block comment"),
                ErrorHandlingRange(12, 12, ErrorHandlingKind.COMMENT, "line comment", "trailing comment"),
                ErrorHandlingRange(13, 13, ErrorHandlingKind.COMMENT, "line comment", "Standalone after trailing"),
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
                ErrorHandlingRange(3, 3, ErrorHandlingKind.DOC_COMMENT, "doc comment", "KDoc summary."),
                ErrorHandlingRange(5, 6, ErrorHandlingKind.COMMENT, "line comment", "Step 1"),
                ErrorHandlingRange(7, 7, ErrorHandlingKind.COMMENT, "block comment", "inline block"),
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
                ErrorHandlingRange(1, 1, ErrorHandlingKind.DOC_COMMENT, "docstring", "Module docstring."),
                ErrorHandlingRange(4, 4, ErrorHandlingKind.DOC_COMMENT, "docstring", "Class docstring."),
                ErrorHandlingRange(7, 7, ErrorHandlingKind.DOC_COMMENT, "docstring", "Function docstring."),
                ErrorHandlingRange(8, 9, ErrorHandlingKind.COMMENT, "line comment", "Header line 1"),
                ErrorHandlingRange(10, 10, ErrorHandlingKind.COMMENT, "line comment", "trailing hash"),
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
                ErrorHandlingRange(1, 3, ErrorHandlingKind.DOC_COMMENT, "doc comment", "Fetch item by id."),
                ErrorHandlingRange(5, 5, ErrorHandlingKind.COMMENT, "line comment", "Validate id"),
                ErrorHandlingRange(6, 6, ErrorHandlingKind.COMMENT, "block comment", "Fallback"),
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
                ErrorHandlingRange(3, 4, ErrorHandlingKind.COMMENT, "line comment", "Line A"),
                ErrorHandlingRange(5, 5, ErrorHandlingKind.COMMENT, "block comment", "Block C"),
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
                ErrorHandlingRange(1, 2, ErrorHandlingKind.DOC_COMMENT, "doc comment", "Outer doc line 1"),
                ErrorHandlingRange(4, 4, ErrorHandlingKind.COMMENT, "line comment", "Regular note"),
                ErrorHandlingRange(5, 5, ErrorHandlingKind.COMMENT, "block comment", "Block note"),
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

        val report = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(listOf(codeFile("config.xml", xml))) }
        assertEquals(1, report.unsupportedFiles)
        val result = report.files.single()
        assertEquals(ErrorHandlingAnalyzer.UNSUPPORTED_LANGUAGE_REASON, result.skippedReason)
        assertEquals(
            listOf(
                ErrorHandlingRange(1, 1, ErrorHandlingKind.COMMENT, "block comment", "Root config"),
                ErrorHandlingRange(3, 3, ErrorHandlingKind.COMMENT, "block comment", "Nested item"),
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
        val result = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(listOf(reviewFile)) }.files.single()
        assertEquals(
            listOf(
                ErrorHandlingRange(
                    3,
                    3,
                    ErrorHandlingKind.COMMENT,
                    "line comment",
                    "Existing comment",
                    ErrorHandlingSide.AFTER,
                    inDiff = false,
                ),
                ErrorHandlingRange(
                    4,
                    4,
                    ErrorHandlingKind.COMMENT,
                    "line comment",
                    "New TODO comment",
                    ErrorHandlingSide.AFTER,
                    inDiff = true,
                ),
            ),
            result.comments(),
        )
    }
}
