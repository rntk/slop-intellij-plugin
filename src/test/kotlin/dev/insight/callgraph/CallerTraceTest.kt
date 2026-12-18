package dev.insight.callgraph

import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CallerTraceTest {
    /** save ← store ← {handle ← main, testStore}; handle ← handle (recursion); loop ← loop2 ← loop. */
    private val graph =
        mapOf(
            1 to listOf(CallerSite(2, "Store.kt", 10)),
            2 to listOf(CallerSite(3, "Api.kt", 5), CallerSite(4, "StoreTest.kt", 7)),
            3 to listOf(CallerSite(5, "Main.kt", 2), CallerSite(3, "Api.kt", 9)),
            6 to listOf(CallerSite(7)),
            7 to listOf(CallerSite(6)),
        )
    private val names = mapOf(1 to "save", 2 to "store", 3 to "handle", 4 to "testStore", 5 to "main", 6 to "loop", 7 to "loop2")
    private val looked = mutableListOf<Int>()

    private fun trace(
        target: Int,
        depth: Int = 10,
        lookups: Int = 30,
    ) = runBlockingWithTimeout {
        traceCallers(target, depth, lookups) { id ->
            looked += id
            CallerLookup(graph[id].orEmpty())
        }
    }

    @Test
    fun `callers are traced breadth first up to the symbols nothing calls`() {
        val trace = trace(1)
        assertEquals(listOf(1, 2, 3, 4, 5), looked)
        assertEquals(setOf(4, 5), trace.entries.toSet())
        assertEquals("Recursion is not a caller", listOf(5), trace.callers.getValue(3).map { it.caller })
        assertEquals(listOf(listOf(4, 2, 1), listOf(5, 3, 2, 1)), trace.chains(5))
        assertEquals(listOf(listOf(4, 2, 1)), trace.chains(1))
    }

    @Test
    fun `depth and search limits stop the trace and say so`() {
        val shallow = trace(1, depth = 3)
        assertEquals(TraceStop.DEPTH, shallow.stops[5])
        assertEquals(TraceStop.ENTRY, shallow.stops[4])
        assertEquals("Chains from entry points come first", listOf(listOf(4, 2, 1), listOf(5, 3, 2, 1)), shallow.chains(5))

        val budget = trace(1, lookups = 2)
        assertEquals(2, budget.lookups)
        assertEquals(TraceStop.BUDGET, budget.stops[3])
        assertEquals(TraceStop.BUDGET, budget.stops[4])
    }

    @Test
    fun `truncated searches with only recursive sites do not prove entry points`() {
        val trace =
            runBlockingWithTimeout {
                traceCallers(1, 5, 10) { id ->
                    when (id) {
                        1 -> CallerLookup(listOf(CallerSite(2), CallerSite(3)))
                        2 -> CallerLookup(listOf(CallerSite(2)), truncated = true)
                        3 -> CallerLookup(listOf(CallerSite(4)))
                        else -> CallerLookup(emptyList())
                    }
                }
            }
        assertEquals(TraceStop.TRUNCATED, trace.stops[2])
        assertEquals(listOf(4), trace.entries)
        assertEquals(listOf(listOf(4, 3, 1), listOf(2, 1)), trace.chains(2))
        val tree = renderCallerTrace(trace, { "f$it" })
        assertTrue(tree, tree.contains("#2 f2 [search truncated"))
    }

    @Test
    fun `a wide first branch cannot hide shorter or confirmed chains`() {
        val trace =
            runBlockingWithTimeout {
                traceCallers(1, 2, 10) { id ->
                    when (id) {
                        1 -> CallerLookup(listOf(CallerSite(2), CallerSite(3), CallerSite(4)))
                        2 -> CallerLookup((5..164).map { CallerSite(it) })
                        3 -> CallerLookup(emptyList(), terminal = "file-level code")
                        else -> CallerLookup(emptyList())
                    }
                }
            }
        val chains = trace.chains(8)
        assertEquals(8, chains.size)
        assertEquals(listOf(listOf(4, 1), listOf(3, 1), listOf(5, 2, 1)), chains.take(3))
    }

    @Test
    fun `paths blocked by a cycle cannot crowd out a route to an entry`() {
        val trace =
            runBlockingWithTimeout {
                traceCallers(1, 10, 10) { id ->
                    val callers =
                        when (id) {
                            1 -> listOf(2, 3)
                            2 -> listOf(4, 5, 6)
                            3 -> listOf(8)
                            4, 5, 8 -> listOf(7)
                            7 -> listOf(2)
                            else -> emptyList()
                        }
                    CallerLookup(callers.map { CallerSite(it) })
                }
            }
        assertEquals(listOf(listOf(6, 2, 1), listOf(6, 2, 7, 8, 3, 1)), trace.chains(2))
    }

    @Test
    fun `terminal symbols and cut searches are reported`() {
        val trace =
            runBlockingWithTimeout {
                traceCallers(1, 5, 10) { id ->
                    when (id) {
                        1 -> CallerLookup(listOf(CallerSite(8, "a.py", 1, call = false)), truncated = true)
                        else -> CallerLookup(listOf(CallerSite(9)), terminal = "file-level code")
                    }
                }
            }
        val text = renderCallerTrace(trace, { "f$it" })
        assertEquals(
            "#1 f1 [more callers exist than were searched]\n  ← #8 f8 — reference at a.py:1 [not followed: file-level code]",
            text,
        )
        assertEquals(listOf(listOf(8, 1)), trace.chains(3))
    }

    @Test
    fun `loops end the trace and the tree marks them and lists shared callers once`() {
        val loop = trace(6)
        assertEquals(emptyList<List<Int>>(), loop.chains(3).filter { it.first() == 6 })
        val text = renderCallerTrace(loop, { names.getValue(it) })
        assertEquals("#6 loop\n  ← #7 loop2\n    ← #6 loop [loop]", text)

        val shared =
            runBlockingWithTimeout {
                traceCallers(1, 5, 10) { id ->
                    CallerLookup(
                        when (id) {
                            1 -> listOf(CallerSite(2), CallerSite(3))
                            2, 3 -> listOf(CallerSite(4))
                            4 -> listOf(CallerSite(5))
                            else -> emptyList()
                        },
                    )
                }
            }
        val tree = renderCallerTrace(shared, { "f$it" })
        assertTrue(tree, tree.contains("    ← #4 f4 [callers listed above]"))
        assertEquals(1, Regex("#5").findAll(tree).count())
        assertEquals(listOf(listOf(5, 4, 2, 1), listOf(5, 4, 3, 1)), shared.chains(5))
        assertEquals("#1 f1\n[5 more lines not shown]", renderCallerTrace(shared, { "f$it" }, maxLines = 1))
    }
}
