package dev.insight.review.errors

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.codeFile
import dev.insight.testing.runBlockingWithTimeout

@Suppress("ktlint:standard:function-naming")
class JavaKotlinConstructsTest : BasePlatformTestCase() {
    private fun scanCode(
        path: String,
        text: String,
    ): FileErrorHandling =
        runBlockingWithTimeout {
            ErrorHandlingAnalyzer(project).analyze(listOf(codeFile(path, text))).files.single()
        }

    private fun FileErrorHandling.of(kind: ErrorHandlingKind): List<Triple<Int, Int, String>> =
        ranges.filter { it.kind == kind }.map { Triple(it.startLine, it.endLine, it.label) }

    fun `test Java control flow constructs`() {
        val code =
            """
            package demo;

            public class Flow {
                int run(int[] xs, boolean flag) {
                    if (flag) {
                        return 1;
                    } else if (xs.length > 2) {
                        return 2;
                    } else {
                        return 3;
                    }
                }

                String pick(boolean b) {
                    if (b) return "a";
                    return b ? "x" : "y";
                }

                void loops(int[] xs) {
                    outer:
                    for (int i = 0; i < 3; i++) {
                        for (int x : xs) {
                            if (x == 0) continue;
                            if (x < 0) break outer;
                        }
                    }
                    while (true) {
                        break;
                    }
                    do {
                        xs[0]++;
                    } while (xs[0] < 3);
                }

                int sw(int k) {
                    switch (k) {
                        case 1:
                            break;
                        default:
                            break;
                    }
                    return switch (k) {
                        case 1 -> 10;
                        default -> 20;
                    };
                }
            }
            """.trimIndent() + "\n"

        val result = scanCode("src/demo/Flow.java", code)
        assertNull(result.skippedReason)

        // The else-if chain on lines 5-11 yields a single outermost condition.
        assertEquals(
            listOf(
                Triple(5, 11, "if / else"),
                Triple(15, 15, "if"),
                Triple(16, 16, "ternary"),
                Triple(23, 23, "if"),
                Triple(24, 24, "if"),
            ),
            result.of(ErrorHandlingKind.CONDITION),
        )
        assertEquals(
            listOf(Triple(36, 41, "switch"), Triple(42, 45, "switch")),
            result.of(ErrorHandlingKind.SWITCH),
        )
        assertEquals(
            listOf(
                Triple(21, 26, "for"),
                Triple(22, 25, "for"),
                Triple(27, 29, "while"),
                Triple(30, 32, "do-while"),
            ),
            result.of(ErrorHandlingKind.LOOP),
        )
        assertEquals(
            listOf(6, 8, 10, 15, 16, 42),
            result.of(ErrorHandlingKind.RETURN).map { it.first },
        )
        assertTrue(result.of(ErrorHandlingKind.RETURN).all { it.third == "return" })
        assertEquals(
            listOf(
                Triple(23, 23, "continue"),
                Triple(24, 24, "break"),
                Triple(28, 28, "break"),
                Triple(38, 38, "break"),
                Triple(40, 40, "break"),
            ),
            result.of(ErrorHandlingKind.JUMP),
        )
    }

    fun `test Java try-with-resources yields TRY_CATCH and RESOURCE_SCOPE`() {
        val code =
            """
            import java.io.*;

            class R {
                void read(File f) throws IOException {
                    try (InputStream in = new FileInputStream(f)) {
                        in.read();
                    }
                }

                void plain() {
                    try {
                        run();
                    } catch (Exception e) {
                    }
                }
            }
            """.trimIndent() + "\n"

        val result = scanCode("R.java", code)
        assertEquals(listOf(Triple(5, 7, "try-with-resources")), result.of(ErrorHandlingKind.RESOURCE_SCOPE))
        assertEquals(
            listOf(Triple(5, 7, "try-with-resources"), Triple(11, 14, "try / catch")),
            result.of(ErrorHandlingKind.TRY_CATCH),
        )
    }

    fun `test Java synchronized statement and method`() {
        val code =
            """
            class S {
                private final Object lock = new Object();

                public synchronized void
                        locked(int a) {
                    a++;
                }

                void block() {
                    synchronized (lock) {
                        notifyAll();
                    }
                }

                void plain() {}
            }
            """.trimIndent() + "\n"

        val result = scanCode("S.java", code)
        assertEquals(
            listOf(Triple(4, 5, "synchronized method"), Triple(10, 12, "synchronized")),
            result.of(ErrorHandlingKind.SPAWN_LOCK),
        )
        assertTrue(result.of(ErrorHandlingKind.ASYNC_AWAIT).isEmpty())
    }

    fun `test Kotlin control flow constructs`() {
        val code =
            """
            package demo

            fun run(xs: List<Int>, flag: Boolean): Int {
                if (flag) {
                    return 1
                } else if (xs.size > 2) {
                    return 2
                } else {
                    return 3
                }
            }

            fun cond(b: Boolean): String {
                if (b) println("x")
                val v = if (b) "a" else "b"
                return v
            }

            fun loops(xs: List<Int>) {
                outer@ for (x in xs) {
                    var i = 0
                    while (i < 3) {
                        i++
                        if (i == 1) continue
                        if (i == 2) break@outer
                    }
                    do {
                        i--
                    } while (i > 0)
                }
                xs.forEach { if (it > 0) return@forEach }
                repeat(2) { }
            }

            fun w(k: Int) = when (k) {
                1 -> "one"
                else -> "other"
            }
            """.trimIndent() + "\n"

        val result = scanCode("src/demo/Flow.kt", code)
        assertEquals(
            listOf(
                Triple(4, 10, "if / else"),
                Triple(14, 14, "if"),
                Triple(15, 15, "if / else"),
                Triple(24, 24, "if"),
                Triple(25, 25, "if"),
                Triple(31, 31, "if"),
            ),
            result.of(ErrorHandlingKind.CONDITION),
        )
        assertEquals(listOf(Triple(35, 38, "when")), result.of(ErrorHandlingKind.SWITCH))
        assertEquals(
            listOf(
                Triple(20, 30, "for"),
                Triple(22, 26, "while"),
                Triple(27, 29, "do-while"),
            ),
            result.of(ErrorHandlingKind.LOOP),
        )
        assertEquals(
            listOf("return", "return", "return", "return", "return@forEach"),
            result.ranges.filter { it.kind == ErrorHandlingKind.RETURN }.map { it.label },
        )
        assertEquals(
            listOf(Triple(24, 24, "continue"), Triple(25, 25, "break")),
            result.of(ErrorHandlingKind.JUMP),
        )
    }

    fun `test Kotlin use blocks are resource scopes`() {
        val code =
            """
            import java.io.File

            fun read(f: File): Int {
                val a = f.inputStream().use { it.read() }
                val b = f.bufferedReader().use {
                    it.readLine()
                }
                return a
            }

            fun unrelated(xs: List<Int>) {
                xs.map { it + 1 }
            }
            """.trimIndent() + "\n"

        val result = scanCode("Use.kt", code)
        assertEquals(
            listOf(Triple(4, 4, ".use { }"), Triple(5, 7, ".use { }")),
            result.of(ErrorHandlingKind.RESOURCE_SCOPE),
        )
    }

    fun `test Kotlin suspend functions cover the signature only`() {
        val code =
            """
            package demo

            suspend fun fetch(
                id: String,
            ): String {
                return id
            }

            suspend fun expr(): Int = 1

            fun normal() {}

            interface Api {
                suspend fun remote(): String
            }
            """.trimIndent() + "\n"

        val result = scanCode("Suspend.kt", code)
        assertEquals(
            listOf(
                Triple(3, 5, "suspend fun"),
                Triple(9, 9, "suspend fun"),
                Triple(14, 14, "suspend fun"),
            ),
            result.of(ErrorHandlingKind.ASYNC_AWAIT),
        )
    }

    fun `test Kotlin spawn and lock calls`() {
        val code =
            """
            import kotlinx.coroutines.*

            val lock = Any()

            fun go(scope: CoroutineScope) {
                synchronized(lock) {
                    println()
                }
                scope.launch {
                    println()
                }
                runBlocking { }
                thread { }
                scope.async { 1 }
                launch(block = { })
                launch()
                other { }
            }
            """.trimIndent() + "\n"

        val result = scanCode("Spawn.kt", code)
        assertEquals(
            listOf(
                Triple(6, 8, "synchronized { }"),
                Triple(9, 11, "launch { }"),
                Triple(12, 12, "runBlocking { }"),
                Triple(13, 13, "thread { }"),
                Triple(14, 14, "async { }"),
                Triple(15, 15, "launch { }"),
            ),
            result.of(ErrorHandlingKind.SPAWN_LOCK),
        )
    }

    fun `test existing error handling still detected alongside constructs`() {
        val code =
            """
            fun f() {
                try {
                    if (true) throw IllegalStateException()
                } catch (e: Exception) {
                }
            }
            """.trimIndent() + "\n"

        val result = scanCode("E.kt", code)
        val errorKinds = result.ranges.filter { it.kind.category == ConstructCategory.ERROR_HANDLING }.map { it.kind }
        assertEquals(listOf(ErrorHandlingKind.TRY_CATCH, ErrorHandlingKind.THROW_RAISE), errorKinds)
        assertEquals(1, result.of(ErrorHandlingKind.CONDITION).size)
    }
}
