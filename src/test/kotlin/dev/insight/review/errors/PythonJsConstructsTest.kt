package dev.insight.review.errors

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.codeFile
import dev.insight.testing.runBlockingWithTimeout

@Suppress("ktlint:standard:function-naming")
class PythonJsConstructsTest : BasePlatformTestCase() {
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

    private fun List<ErrorHandlingRange>.of(kind: ErrorHandlingKind) = filter { it.kind == kind }.map { it.startLine to it.label }

    fun `test Python control flow`() {
        val code =
            """
            def run(items, flag):
                if flag:
                    pass
                elif items:
                    pass
                else:
                    pass
                if flag:
                    pass
                x = 1 if flag else 2
                for i in items:
                    if i:
                        continue
                    break
                while flag:
                    return x
                match x:
                    case 1:
                        pass
                squares = [n for n in items]
            """.trimIndent() + "\n"

        val ranges = scan("src/flow.py", code)
        assertEquals(
            listOf(2 to "if / else", 8 to "if", 10 to "ternary", 12 to "if"),
            ranges.of(ErrorHandlingKind.CONDITION),
        )
        assertEquals(listOf(17 to "match"), ranges.of(ErrorHandlingKind.SWITCH))
        assertEquals(listOf(11 to "for", 15 to "while"), ranges.of(ErrorHandlingKind.LOOP))
        assertEquals(listOf(16 to "return"), ranges.of(ErrorHandlingKind.RETURN))
        assertEquals(listOf(13 to "continue", 14 to "break"), ranges.of(ErrorHandlingKind.JUMP))
        val ifElse = ranges.single { it.label == "if / else" }
        assertEquals(2, ifElse.startLine)
        assertEquals(7, ifElse.endLine)
        assertTrue(ranges.none { it.kind.category != ConstructCategory.CONTROL_FLOW })
    }

    fun `test Python resources and async`() {
        val code =
            """
            async def fetch(path, session):
                with open(path) as f:
                    data = f.read()
                async with session.get(path) as resp:
                    body = await resp.text()
                async for chunk in resp.content:
                    print(chunk)
                return await finish(body)

            def sync():
                pass
            """.trimIndent() + "\n"

        val ranges = scan("src/io.py", code)
        assertEquals(
            listOf(2 to "with", 4 to "async with"),
            ranges.of(ErrorHandlingKind.RESOURCE_SCOPE),
        )
        assertEquals(
            listOf(1 to "async def", 5 to "await", 8 to "await"),
            ranges.of(ErrorHandlingKind.ASYNC_AWAIT),
        )
        assertEquals(listOf(6 to "async for"), ranges.of(ErrorHandlingKind.LOOP))
        val signature = ranges.single { it.label == "async def" }
        assertEquals(1, signature.endLine)
        assertTrue(ranges.none { it.kind == ErrorHandlingKind.SPAWN_LOCK })
    }

    fun `test JavaScript control flow`() {
        val code =
            """
            function run(items, flag) {
                if (flag) {
                    return 1;
                } else if (items) {
                    return 2;
                } else {
                    return 3;
                }
                if (flag) { return 0; }
                const x = flag ? 1 : 2;
                switch (x) {
                    case 1:
                        break;
                    default:
                        break;
                }
                for (let i = 0; i < 3; i++) { continue; }
                for (const k in items) {}
                for (const v of items) {}
                while (flag) { break; }
                do { flag = false; } while (flag);
                outer: for (;;) { break outer; }
                items.forEach((n) => n);
            }
            """.trimIndent() + "\n"

        val ranges = scan("src/flow.js", code)
        assertEquals(
            listOf(2 to "if / else", 9 to "if", 10 to "ternary"),
            ranges.of(ErrorHandlingKind.CONDITION),
        )
        assertEquals(listOf(11 to "switch"), ranges.of(ErrorHandlingKind.SWITCH))
        assertEquals(
            listOf(
                17 to "for",
                18 to "for-in",
                19 to "for-of",
                20 to "while",
                21 to "do-while",
                22 to "for",
            ),
            ranges.of(ErrorHandlingKind.LOOP),
        )
        assertEquals(
            listOf(3, 5, 7, 9).map { it to "return" },
            ranges.of(ErrorHandlingKind.RETURN),
        )
        assertEquals(
            listOf(13 to "break", 15 to "break", 17 to "continue", 20 to "break", 22 to "break"),
            ranges.of(ErrorHandlingKind.JUMP),
        )
        val ifElse = ranges.single { it.label == "if / else" }
        assertEquals(8, ifElse.endLine)
    }

    fun `test TypeScript async functions and await`() {
        val code =
            """
            export async function load(id: string): Promise<string> {
                const res = await fetch(id);
                return res.text();
            }

            class Api {
                async get(id: string) {
                    return await this.load(id);
                }
            }

            const direct = async (id: string) => {
                await load(id);
            };
            const short = async (id: string) => load(id);
            const plain = (id: string) => id;
            """.trimIndent() + "\n"

        val ranges = scan("src/api.ts", code)
        assertEquals(
            listOf(
                1 to "async function",
                2 to "await",
                7 to "async function",
                8 to "await",
                12 to "async function",
                13 to "await",
                15 to "async function",
            ),
            ranges.of(ErrorHandlingKind.ASYNC_AWAIT),
        )
        val signatures = ranges.filter { it.label == "async function" }
        assertEquals(listOf(1, 7, 12, 15), signatures.map { it.endLine })
        assertTrue(ranges.none { it.kind == ErrorHandlingKind.RESOURCE_SCOPE || it.kind == ErrorHandlingKind.SPAWN_LOCK })
    }
}
