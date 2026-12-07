package dev.insight.callgraph

import com.intellij.psi.PsiNamedElement
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.graph.CallGraphResult
import dev.insight.graph.CallSite
import dev.insight.graph.ExitSite
import dev.insight.graph.SourceSite

@Suppress("ktlint:standard:function-naming")
class CallSiteAnalyzerTest : BasePlatformTestCase() {
    private val java =
        """
        class Order {
            void save(int n) {
                if (n > 0) {
                    store();
                } else if (n < 0) {
                    audit();
                } else {
                    throw new IllegalStateException();
                }
                for (int i = 0; i < n; i++) {
                    store();
                }
                try {
                    audit();
                } catch (RuntimeException e) {
                    store();
                    return;
                }
                int v = n > 1 ? count() : 0;
                switch (n) {
                    case 1:
                        store();
                        break;
                    default:
                        audit();
                }
                Runnable r = () -> { store(); return; };
                do {
                    store();
                } while (n < 0);
            }
            void store() {}
            void audit() {}
            int count() { return 1; }
            void other() { store(); class Local { void inner() { audit(); } } }
        }
        """.trimIndent()

    private class Built(
        val result: CallGraphResult,
        val ids: Map<String, Int>,
    )

    private fun build(
        snapshot: Boolean,
        text: String = java,
        name: String = "Order.java",
    ): Built {
        val file = myFixture.configureByText(name, text)
        val built = ProjectGraphAnalyzer.buildFileSet(project, listOf(file))
        val methods =
            built.graph.nodes.filter {
                built.pointers[it.id]?.element is PsiNamedElement && it.kind == dev.insight.graph.SymbolKind.FUNCTION
            }
        val ids = methods.associate { (built.pointers[it.id]!!.element as PsiNamedElement).name!! to it.id }
        val graph = built.graph.copy(projectGraph = snapshot)
        return Built(CallGraphResult(graph, built.pointers, built.occurrences), ids)
    }

    private fun describe(
        built: Built,
        site: SourceSite,
    ): String {
        val names = built.ids.entries.associate { it.value to it.key }
        val frames = site.frames.joinToString("/") { "${it.kind}:${it.label}${if (it.otherwise) "!" else ""}" }
        return when (site) {
            is CallSite -> "call ${names[site.callee]} [$frames]"
            is ExitSite -> "${site.keyword} [$frames]"
        }
    }

    private val kotlin =
        """
        fun run(n: Int?, xs: List<Int>) {
            val v = n ?: return
            when (v) {
                1 -> store()
                else -> { audit(); return }
            }
            xs.forEach { if (it > 0) return@forEach; store() }
            if (v > 2) { store(); return }
            store()
        }
        fun store() {}
        fun audit() {}
        """.trimIndent()

    private val python =
        """
        def run(n):
            if n > 0:
                store()
            elif n < 0:
                audit()
            else:
                raise ValueError()
            x = store() if n else audit()
            while n:
                store()
            match n:
                case 1:
                    store()
                case _:
                    audit()
            try:
                store()
            except ValueError:
                audit()
                return
        def store(): pass
        def audit(): pass
        """.trimIndent()

    private val javaSites =
        listOf(
            "call store [BRANCH:n > 0]",
            "call audit [BRANCH:n < 0]",
            "throw [BRANCH:!]",
            "call store [LOOP:for (int i = 0; i < n; i++)]",
            "call audit []",
            "call store [ERROR:RuntimeException e]",
            "return [ERROR:RuntimeException e]",
            "call count [BRANCH:n > 1]",
            "call store [CASE:1]",
            "call audit [CASE:!]",
            "call store []",
            "call store [LOOP:repeat while (n < 0);]",
        )

    private fun sites(
        built: Built,
        caller: String,
        callees: Collection<String> = built.ids.keys,
    ) = CallSiteAnalyzer
        .collect(built.result, listOf(built.ids.getValue(caller)), callees.map { built.ids.getValue(it) })
        .getValue(built.ids.getValue(caller))
        .map { describe(built, it) }

    fun testResolvedJavaCallsCarryTheirControlFramesAndExitsEndBranches() {
        assertEquals(javaSites, sites(build(snapshot = false), "save"))
    }

    fun testSnapshotCallsAreReadFromOccurrencesAndExitsFromSource() {
        assertEquals(javaSites, sites(build(snapshot = true), "save"))
    }

    fun testNestedClassesAndLambdaReturnsAreNotThisFunctionsExits() {
        val built = build(snapshot = false)
        // `other` has one call; the local class's `audit()` belongs to `inner`, which is not a node of the chart's callers here.
        assertEquals(listOf("call store []"), sites(built, "other"))
        // The `return` inside the lambda leaves the lambda, so only the two branch exits are reported.
        assertEquals(
            listOf("throw", "return"),
            sites(build(snapshot = false), "save")
                .filter {
                    !it.startsWith("call")
                }.map { it.substringBefore(" ") },
        )
    }

    fun testCalleesRestrictCallsButNotExits() {
        val built = build(snapshot = false)
        assertEquals(
            listOf(
                "call audit [BRANCH:n < 0]",
                "throw [BRANCH:!]",
                "call audit []",
                "return [ERROR:RuntimeException e]",
                "call audit [CASE:!]",
            ),
            sites(built, "save", setOf("audit")),
        )
        assertEquals(
            listOf("throw [BRANCH:!]", "return [ERROR:RuntimeException e]"),
            sites(built, "save", emptySet()),
        )
    }

    fun testSnapshotCalleesRestrictCallsButNotExits() {
        val built = build(snapshot = true)
        assertEquals(
            listOf("throw [BRANCH:!]", "return [ERROR:RuntimeException e]"),
            sites(built, "save", emptySet()),
        )
        assertEquals(javaSites.filter { "store" !in it && "count" !in it }, sites(built, "save", setOf("audit")))
    }

    fun testCallersAreDeduplicatedAndMissingOnesSkipped() {
        for (snapshot in listOf(false, true)) {
            val built = build(snapshot)
            val save = built.ids.getValue("save")
            val unknown = built.result.graph.nodes.size + 5
            val result = CallSiteAnalyzer.collect(built.result, listOf(save, save, unknown), built.ids.values)
            if (snapshot) {
                // Snapshots answer for every requested caller; one without source has only recorded occurrences.
                assertEquals(setOf(save, unknown), result.keys)
                assertTrue(result.getValue(unknown).isEmpty())
            } else {
                assertEquals(setOf(save), result.keys)
            }
            assertEquals(javaSites.size, result.getValue(save).size)
        }
    }

    fun testStalePointersAreSkipped() {
        val built = build(snapshot = false)
        val save = built.ids.getValue("save")
        val pointers = built.result.pointers.toMutableList()
        pointers[save] = null
        val stale = CallGraphResult(built.result.graph, pointers, built.result.occurrences)
        assertTrue(CallSiteAnalyzer.collect(stale, listOf(save), built.ids.values).isEmpty())
    }

    fun testRecursiveCallsAreNotCallSites() {
        val built = build(snapshot = false, text = "class R { void f(int n) { if (n > 0) { f(n - 1); g(); } } void g() {} }")
        assertEquals(listOf("call g [BRANCH:n > 0]"), sites(built, "f"))
    }

    fun testKotlinExitsInsideExpressionsAndLabeledReturnsAreNotReported() {
        val built = build(snapshot = false, text = kotlin, name = "order.kt")
        assertEquals(
            listOf(
                "call store [CASE:1]",
                "call audit [CASE:!]",
                "return [CASE:!]",
                "call store []",
                "call store [BRANCH:v > 2]",
                "return [BRANCH:v > 2]",
                "call store []",
            ),
            sites(built, "run", setOf("store", "audit")),
        )
    }

    fun testPythonBranchesCasesLoopsAndHandlers() {
        val built = build(snapshot = false, text = python, name = "order.py")
        assertEquals(
            listOf(
                "call store [BRANCH:n > 0]",
                "call audit [BRANCH:n < 0]",
                "raise [BRANCH:!]",
                "call store [BRANCH:n]",
                "call audit [BRANCH:!]",
                "call store [LOOP:while n]",
                "call store [CASE:1]",
                "call audit [CASE:!]",
                "call store []",
                "call audit [ERROR:ValueError]",
                "return [ERROR:ValueError]",
            ),
            sites(built, "run"),
        )
    }

    fun testSiteOffsetsAndTextPointAtTheCall() {
        val built = build(snapshot = false)
        val first =
            CallSiteAnalyzer
                .collect(built.result, listOf(built.ids.getValue("save")), built.ids.values)
                .values
                .single()
                .first()
        first as CallSite
        assertEquals("store()", first.text)
        assertEquals(java.indexOf("store();"), first.startOffset)
        assertEquals(java.indexOf("store();") + "store()".length, first.offset)
    }

    fun testWordsOfAPsiElementComeFromItsClassName() {
        val file = myFixture.configureByText("Order.java", java)
        val ifStatement =
            generateSequence(
                file.findElementAt(java.indexOf("if (n")),
            ) { it.parent }.first { it.javaClass.simpleName.contains("If") }
        assertTrue("If" in CallSiteAnalyzer.words(ifStatement))
        assertFalse("Impl" in CallSiteAnalyzer.words(ifStatement))
    }
}
