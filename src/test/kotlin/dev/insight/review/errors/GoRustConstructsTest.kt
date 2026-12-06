package dev.insight.review.errors

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.codeFile
import dev.insight.testing.runBlockingWithTimeout

@Suppress("ktlint:standard:function-naming")
class GoRustConstructsTest : BasePlatformTestCase() {
    private fun scan(
        path: String,
        text: String,
    ): List<ErrorHandlingRange> =
        runBlockingWithTimeout {
            ErrorHandlingAnalyzer(project)
                .analyze(listOf(codeFile(path, text)))
                .files
                .single()
                .ranges
        }

    private fun List<ErrorHandlingRange>.labels(kind: ErrorHandlingKind): List<Pair<Int, String>> =
        filter { it.kind == kind }.map { it.startLine to it.label }

    fun `test Go control flow constructs`() {
        val code =
            """
            package main

            func run(v interface{}, xs []int) int {
                if len(xs) > 0 {
                    return 1
                } else if len(xs) > 1 {
                    return 2
                } else {
                    return 3
                }
                if v == nil {
                    return 0
                }
                switch len(xs) {
                case 1:
                    fallthrough
                default:
                }
                switch v.(type) {
                case int:
                }
                for i := 0; i < 3; i++ {
                    continue
                }
                for range xs {
                    break
                }
                goto done
            done:
                return 4
            }
            """.trimIndent() + "\n"

        val ranges = scan("cmd/flow.go", code)
        assertEquals(listOf(4 to "if / else", 11 to "if"), ranges.labels(ErrorHandlingKind.CONDITION))
        assertEquals(listOf(14 to "switch", 19 to "type switch"), ranges.labels(ErrorHandlingKind.SWITCH))
        assertEquals(listOf(22 to "for", 25 to "for"), ranges.labels(ErrorHandlingKind.LOOP))
        assertEquals(
            listOf(5, 7, 9, 12, 30).sorted(),
            ranges.filter { it.kind == ErrorHandlingKind.RETURN }.map { it.startLine }.sorted(),
        )
        assertEquals(
            listOf(16 to "fallthrough", 23 to "continue", 26 to "break", 28 to "goto"),
            ranges.labels(ErrorHandlingKind.JUMP),
        )
    }

    fun `test Go defer go and select`() {
        val code =
            """
            package main

            func run(ch chan int, done chan struct{}) {
                defer close(done)
                go func() {
                    ch <- 1
                }()
                select {
                case v := <-ch:
                    _ = v
                case <-done:
                }
            }
            """.trimIndent() + "\n"

        val ranges = scan("cmd/conc.go", code)
        assertEquals(listOf(4 to "defer"), ranges.labels(ErrorHandlingKind.RESOURCE_SCOPE))
        assertEquals(listOf(5 to "go", 8 to "select"), ranges.labels(ErrorHandlingKind.SPAWN_LOCK))
        assertTrue(ranges.none { it.kind == ErrorHandlingKind.ASYNC_AWAIT })
    }

    fun `test Go err nil check is reported as error check and condition`() {
        val code =
            """
            package main

            func run() error {
                if err := step(); err != nil {
                    return err
                }
                return nil
            }
            """.trimIndent() + "\n"

        val ranges = scan("cmd/err.go", code)
        assertEquals(listOf(4 to "if err != nil"), ranges.labels(ErrorHandlingKind.ERROR_CHECK))
        assertEquals(listOf(4 to "if"), ranges.labels(ErrorHandlingKind.CONDITION))
        val check = ranges.single { it.kind == ErrorHandlingKind.ERROR_CHECK }
        val condition = ranges.single { it.kind == ErrorHandlingKind.CONDITION }
        assertEquals(check.startLine to check.endLine, condition.startLine to condition.endLine)
    }

    fun `test Rust control flow constructs`() {
        val code =
            """
            fn run(xs: Vec<i32>, o: Option<i32>) -> i32 {
                if xs.is_empty() {
                    return 0;
                } else if xs.len() > 1 {
                    return 1;
                } else {
                    println!("one");
                }
                if let Some(v) = o {
                    println!("{}", v);
                }
                match xs.len() {
                    0 => 0,
                    _ => 1,
                };
                loop {
                    break;
                }
                while xs.len() > 3 {
                    continue;
                }
                while let Some(x) = o {
                    println!("{}", x);
                }
                for x in &xs {
                    println!("{}", x);
                }
                0
            }
            """.trimIndent() + "\n"

        val ranges = scan("src/flow.rs", code)
        assertEquals(listOf(2 to "if / else", 9 to "if let"), ranges.labels(ErrorHandlingKind.CONDITION))
        assertEquals(listOf(12 to "match"), ranges.labels(ErrorHandlingKind.SWITCH))
        assertEquals(
            listOf(16 to "loop", 19 to "while", 22 to "while let", 25 to "for"),
            ranges.labels(ErrorHandlingKind.LOOP),
        )
        assertEquals(listOf(3 to "return", 5 to "return"), ranges.labels(ErrorHandlingKind.RETURN))
        assertEquals(listOf(17 to "break", 20 to "continue"), ranges.labels(ErrorHandlingKind.JUMP))
        assertTrue(ranges.none { it.kind == ErrorHandlingKind.RESOURCE_SCOPE })
    }

    fun `test Rust if let on Result is reported as result option and condition`() {
        val code =
            """
            fn run(r: Result<i32, String>) {
                if let Err(e) = r {
                    println!("{}", e);
                }
            }
            """.trimIndent() + "\n"

        val ranges = scan("src/res.rs", code)
        assertEquals(listOf(2 to "if let Result/Option"), ranges.labels(ErrorHandlingKind.RESULT_OPTION))
        assertEquals(listOf(2 to "if let"), ranges.labels(ErrorHandlingKind.CONDITION))
    }

    fun `test Rust async await spawn and lock`() {
        val code =
            """
            /// Docs.
            #[inline]
            pub async fn fetch(
                url: &str,
            ) -> u32 {
                let data = get(url).await;
                let block = async {
                    1
                };
                let handle = tokio::spawn(async move { 2 });
                std::thread::spawn(|| {});
                let guard = state.lock().unwrap();
                data
            }

            trait Api {
                async fn call(&self);
            }
            """.trimIndent() + "\n"

        val ranges = scan("src/conc.rs", code)
        val async = ranges.filter { it.kind == ErrorHandlingKind.ASYNC_AWAIT }
        val signature = async.single { it.label == "async fn" && it.startLine == 3 }
        assertEquals(5, signature.endLine)
        assertEquals("pub async fn fetch(", signature.summary)
        assertEquals(
            listOf(3 to "async fn", 6 to ".await", 7 to "async block", 10 to "async block", 17 to "async fn"),
            async.map { it.startLine to it.label },
        )
        assertEquals(
            listOf(10 to "spawn", 11 to "spawn", 12 to ".lock()"),
            ranges.labels(ErrorHandlingKind.SPAWN_LOCK),
        )
    }
}
