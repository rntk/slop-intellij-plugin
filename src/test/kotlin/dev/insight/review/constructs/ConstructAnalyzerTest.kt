package dev.insight.review.constructs

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.codeFile
import dev.insight.diff.ReviewFile
import dev.insight.testing.runBlockingWithTimeout

@Suppress("ktlint:standard:function-naming")
class ConstructAnalyzerTest : BasePlatformTestCase() {
    private fun scanCode(
        path: String,
        text: String,
    ): FileConstructs =
        runBlockingWithTimeout {
            ConstructAnalyzer(project).analyze(listOf(codeFile(path, text))).files.single()
        }

    fun `test Java error handling extraction`() {
        val code =
            """
            package demo;
            import java.io.*;

            public class Service {
                public void run(File f) throws IOException {
                    assert f != null;
                    try (InputStream in = new FileInputStream(f)) {
                        if (in.read() < 0) {
                            throw new IOException("eof");
                        }
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                }
            }
            """.trimIndent() + "\n"

        val result = scanCode("src/demo/Service.java", code)
        assertNull(result.skippedReason)
        val summary = result.ranges.map { Triple(it.startLine, it.kind, it.label) }
        assertTrue(Triple(5, ConstructKind.THROW_RAISE, "throws") in summary)
        assertTrue(Triple(6, ConstructKind.ASSERTION, "assert") in summary)
        assertTrue(Triple(7, ConstructKind.TRY_CATCH, "try-with-resources") in summary)
        assertTrue(Triple(9, ConstructKind.THROW_RAISE, "throw") in summary)
        assertTrue(Triple(12, ConstructKind.THROW_RAISE, "throw") in summary)
    }

    fun `test Kotlin error handling extraction`() {
        val code =
            """
            package demo

            fun load(id: String?): Result<String> {
                val valid = requireNotNull(id)
                check(valid.isNotEmpty())
                return runCatching {
                    if (valid == "bad") throw IllegalStateException("bad")
                    valid
                }.recover {
                    return Result.failure(it)
                }
            }

            fun failFast(): Nothing = error("boom")

            fun safeTry() {
                try {
                    load("x")
                } catch (e: Exception) {
                    throw e
                }
            }
            """.trimIndent() + "\n"

        val result = scanCode("src/demo/Loader.kt", code)
        val byLabel = result.ranges.associateBy { it.label }
        assertEquals(4, byLabel["requireNotNull(...)"]?.startLine)
        assertEquals(ConstructKind.ASSERTION, byLabel["requireNotNull(...)"]?.kind)
        assertEquals(5, byLabel["check(...)"]?.startLine)
        assertEquals(6, byLabel["runCatching"]?.startLine)
        assertEquals(ConstructKind.RESULT_OPTION, byLabel["runCatching"]?.kind)
        assertEquals(9, byLabel[".recover()"]?.startLine)
        assertEquals(10, byLabel["Result.failure"]?.startLine)
        assertEquals(14, byLabel["error(...)"]?.startLine)
        assertEquals(17, byLabel["try / catch"]?.startLine)
        assertEquals(20, byLabel["throw"]?.startLine)
    }

    fun `test Python error handling extraction`() {
        val code =
            """
            def parse(raw):
                assert raw is not None
                try:
                    if not raw:
                        raise ValueError("empty")
                    return int(raw)
                except ValueError as err:
                    raise RuntimeError("bad") from err
            """.trimIndent() + "\n"

        val result = scanCode("src/parser.py", code)
        val items = result.ranges.map { Triple(it.startLine, it.kind, it.label) }
        assertTrue(Triple(2, ConstructKind.ASSERTION, "assert") in items)
        assertTrue(Triple(3, ConstructKind.TRY_CATCH, "try / except") in items)
        assertTrue(Triple(5, ConstructKind.THROW_RAISE, "raise") in items)
        assertTrue(Triple(8, ConstructKind.THROW_RAISE, "raise") in items)
    }

    fun `test Go error checks panics and recovers`() {
        val code =
            """
            package main

            import (
                "errors"
                "fmt"
                "log"
            )

            func handle() error {
                defer func() {
                    if r := recover(); r != nil {
                        log.Println(r)
                    }
                }()
                if err := step(); err != nil {
                    if errors.Is(err, errors.New("fatal")) {
                        panic(err)
                    }
                    return fmt.Errorf("wrap: %w", err)
                }
                return nil
            }
            """.trimIndent() + "\n"

        val result = scanCode("cmd/main.go", code)
        val labels = result.ranges.map { it.label to it.kind }
        assertTrue(("recover()" to ConstructKind.PANIC_RECOVER) in labels)
        assertTrue(("if err != nil" to ConstructKind.ERROR_CHECK) in labels)
        assertTrue(("if errors.Is/As" to ConstructKind.ERROR_CHECK) in labels)
        assertTrue(("errors.New" to ConstructKind.ERROR_CHECK) in labels)
        assertTrue(("panic(...)" to ConstructKind.PANIC_RECOVER) in labels)
        assertTrue(("fmt.Errorf" to ConstructKind.ERROR_CHECK) in labels)
    }

    fun `test Rust Result Option panic and assert extraction`() {
        val code =
            """
            fn process(input: Option<i32>) -> Result<i32, &'static str> {
                assert_eq!(input.is_some(), true);
                let Some(val_num) = input else {
                    return Err("missing");
                };
                let parsed = helper(val_num)?;
                let v = match input {
                    Some(x) => x,
                    None => 0,
                };
                if let Err(e) = helper(v) {
                    panic!("failed: {}", e);
                }
                Ok(parsed.unwrap())
            }

            fn helper(x: i32) -> Result<i32, &'static str> { Ok(x) }
            """.trimIndent() + "\n"

        val result = scanCode("src/lib.rs", code)
        val labels = result.ranges.map { it.label to it.kind }
        assertTrue(("assert_eq!" to ConstructKind.ASSERTION) in labels)
        assertTrue(("let ... else" to ConstructKind.RESULT_OPTION) in labels)
        assertTrue(("Err(...)" to ConstructKind.RESULT_OPTION) in labels)
        assertTrue(("? operator" to ConstructKind.RESULT_OPTION) in labels)
        assertTrue(("match Result/Option" to ConstructKind.RESULT_OPTION) in labels)
        assertTrue(("if let Result/Option" to ConstructKind.RESULT_OPTION) in labels)
        assertTrue(("panic!" to ConstructKind.PANIC_RECOVER) in labels)
        assertTrue((".unwrap()" to ConstructKind.RESULT_OPTION) in labels)
    }

    fun `test JavaScript and TypeScript error handling extraction`() {
        val code =
            """
            export async function fetchItem(id: string) {
                try {
                    if (!id) {
                        throw new Error("missing id");
                    }
                    return await Promise.reject("boom").catch((e) => {
                        throw e;
                    });
                } catch (err) {
                    return Promise.reject(err);
                }
            }
            """.trimIndent() + "\n"

        val result = scanCode("src/client.ts", code)
        val labels = result.ranges.map { it.label to it.kind }
        assertTrue(("try / catch" to ConstructKind.TRY_CATCH) in labels)
        assertTrue(("throw" to ConstructKind.THROW_RAISE) in labels)
        assertTrue(("Promise.reject()" to ConstructKind.THROW_RAISE) in labels)
        assertTrue((".catch()" to ConstructKind.RESULT_OPTION) in labels)
    }

    fun `test Diff Review marks changed lines and deleted file BEFORE side`() {
        val beforeText =
            """
            package demo;
            public class A {
                void unchanged() {
                    try { work(); } catch (Exception e) {}
                }
            }
            """.trimIndent() + "\n"

        val afterText =
            """
            package demo;
            public class A {
                void unchanged() {
                    try { work(); } catch (Exception e) {}
                }
                void added() {
                    throw new IllegalStateException("new");
                }
            }
            """.trimIndent() + "\n"

        val patch =
            """
            @@ -4,2 +4,5 @@
                     try { work(); } catch (Exception e) {}
                 }
            +    void added() {
            +        throw new IllegalStateException("new");
            +    }
             }
            """.trimIndent() + "\n"

        val modified = ReviewFile("src/demo/A.java", "/p/src/demo/A.java", null, "modified", patch, "fp1", beforeText, afterText)
        val deleted = ReviewFile("src/demo/Gone.java", "/p/src/demo/Gone.java", null, "deleted", "", "fp2", before = beforeText, after = "")

        val report = runBlockingWithTimeout { ConstructAnalyzer(project).analyze(listOf(modified, deleted)) }
        val modFile = report.files.first { it.path == "src/demo/A.java" }
        assertEquals(2, modFile.ranges.size)
        assertFalse(modFile.ranges[0].inDiff)
        assertTrue(modFile.ranges[1].inDiff)
        assertEquals(ConstructSide.AFTER, modFile.ranges[1].side)

        val delFile = report.files.first { it.path == "src/demo/Gone.java" }
        assertEquals(1, delFile.ranges.size)
        assertEquals(ConstructSide.BEFORE, delFile.ranges.single().side)
        assertTrue(delFile.ranges.single().inDiff)
    }
}
