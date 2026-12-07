package dev.insight.callgraph

import com.google.gson.JsonParser
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.ModalTaskOwner
import com.intellij.platform.ide.progress.runWithModalProgressBlocking
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.SmartPointerManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.ToolInputException
import dev.insight.enrichment.Effects
import dev.insight.enrichment.Enrichment
import dev.insight.enrichment.EnrichmentInput
import dev.insight.enrichment.EnrichmentSnapshot
import dev.insight.enrichment.EnrichmentStats
import dev.insight.enrichment.Flow
import dev.insight.enrichment.FlowChartLens
import dev.insight.enrichment.FunctionRole
import dev.insight.enrichment.FunctionSummary
import dev.insight.enrichment.NodeAnnotation
import dev.insight.enrichment.SymbolFacts
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.CallGraphResult
import dev.insight.graph.CallSite
import dev.insight.graph.FlowRegionEvidence
import dev.insight.graph.FlowStart
import dev.insight.graph.SourceSite
import dev.insight.graph.occurrenceId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Path

@Suppress("ktlint:standard:function-naming")
class FlowChartChatContextTest : BasePlatformTestCase() {
    fun `test graph availability and revisions guard chat tools and links`() {
        val host = host()
        val chat = FlowChartChatContext(host)
        val built = host.result
        runChat {
            assertEquals(1, json(chat.state(0))["revision"].asInt)
            assertEquals(1, json(chat.describe(1, 1, 0))["relationships_total"].asInt)

            withContext(Dispatchers.EDT) {
                assertEquals("store", chat.referenceName(1, 1))
                assertNull(chat.openReference(1, 1))
                assertEquals(1, host.canvas.selectedNode)
                chat.hoverReference(1, 1)
                assertEquals(1, host.canvas.hoveredNode)
                host.revision++
                chat.hoverReference(1, 1)
                assertNull(host.canvas.hoveredNode)
                assertNull(chat.referenceName(1, 1))
                assertTrue(chat.openReference(1, 0).orEmpty().contains("stale"))
                assertEquals(1, host.canvas.selectedNode)
            }
            assertToolError("Stale graph revision") { chat.apply("add_chart_nodes", 1, listOf(0)) }

            withContext(Dispatchers.EDT) { host.building = true }
            assertTrue(json(chat.state(0))["status"].asString.contains("building"))
            assertToolError("Graph is rebuilding") { chat.describe(2, 1, 0) }
            withContext(Dispatchers.EDT) {
                assertTrue(chat.openBeat(2, 1, null).orEmpty().contains("rebuilding"))
                host.building = false
                host.result = null
            }
            assertToolError("Graph is not ready") { chat.describe(2, 1, 0) }
            withContext(Dispatchers.EDT) {
                host.result = built
                host.disposed = true
                assertEquals("Chart closed.", chat.openReference(2, 1))
                assertEquals("Chart closed.", chat.openBeat(2, 1, null))
            }
            assertToolError("Chart closed") { chat.state(0) }
        }
    }

    fun `test function outline reads source once and reuses the stored sites`() {
        val host = sourceHost()
        val chat = FlowChartChatContext(host)
        runChat {
            assertToolError("Stale graph revision") { chat.functionOutline(0, listOf(0)) }
            assertToolError("Give 1 to 5 node IDs") { chat.functionOutline(1, emptyList()) }

            val outline = json(chat.functionOutline(1, listOf(0)))["functions"].asJsonArray.single().asJsonObject
            assertTrue(outline["call_sites_loaded"].asBoolean)
            val call = outline["call_sites"].asJsonArray.single().asJsonObject
            assertEquals(1, call["callee_node_id"].asInt)
            assertTrue(call["text"].asString.contains("store()"))
            assertEquals(outline, json(chat.functionOutline(1, listOf(0)))["functions"].asJsonArray.single().asJsonObject)
            withContext(Dispatchers.EDT) {
                assertEquals(listOf(listOf(0)), host.reads)
                assertEquals(setOf(0), host.cachedFacts.keys)
            }
        }
    }

    fun `test story captures snippets and links only navigate the active story`() {
        val host = sourceHost()
        val chat = FlowChartChatContext(host)
        val first = ChartScene(nodes = listOf(SceneNode(0, SceneRole.FOCUS)), snippets = listOf(SceneSnippet(0, 3, 3)))
        val second = ChartScene(nodes = listOf(SceneNode(1, SceneRole.SINK)), snippets = listOf(SceneSnippet(1, 5, 5)))
        val beats = listOf(StoryBeat("Save the order", first), StoryBeat("Store the order", second))
        runChat {
            assertToolError("Stale graph revision") { chat.showScene(0, first) }
            assertToolError("outside function") {
                chat.showScene(1, first.copy(snippets = listOf(SceneSnippet(0, 5, 5))))
            }
            withContext(Dispatchers.EDT) { assertTrue(host.canvas.scene.isEmpty) }

            chat.showScene(1, first)
            withContext(Dispatchers.EDT) {
                val snippet =
                    host.canvas.scene.snippets
                        .single()
                assertTrue(snippet.path.orEmpty().endsWith("Order.java"))
                assertEquals(listOf("    store();"), snippet.lines)
                assertNotNull(snippet.hash)
            }

            chat.presentStory(1, "Order", beats)
            val storyId =
                withContext(Dispatchers.EDT) {
                    val id = requireNotNull(chat.storyId)
                    assertEquals("Store the order", chat.beatTitle(1, 2, id))
                    assertNull(chat.openBeat(1, 2, id))
                    assertEquals(1, host.canvas.selectedNode)
                    assertEquals(
                        listOf("  void store() {}"),
                        host.canvas.scene.snippets
                            .single()
                            .lines,
                    )
                    id
                }
            chat.clearScene(1)
            withContext(Dispatchers.EDT) {
                assertNull(chat.storyId)
                assertNull(chat.beatTitle(1, 2, storyId))
                assertTrue(host.canvas.scene.isEmpty)
            }
        }
    }

    fun `test the last session can undo a reply but cannot restore across a rebuild`() {
        val host = host()
        val first = FlowChartChatContext(host)
        val second = FlowChartChatContext(host)
        val scene = ChartScene(title = "Save", nodes = listOf(SceneNode(0, SceneRole.FOCUS)))
        runChat {
            withContext(Dispatchers.EDT) { first.beginReply() }
            first.showScene(1, scene)
            first.apply("add_chart_nodes", 1, listOf(1))
            withContext(Dispatchers.EDT) {
                assertTrue(first.restorable)
                assertTrue(first.restore())
                assertTrue(host.canvas.scene.isEmpty)
                assertTrue(
                    host.canvas.board.starts
                        .isEmpty(),
                )
                assertFalse(first.restorable)
                first.beginReply()
            }
            first.showScene(1, scene)
            withContext(Dispatchers.EDT) { second.beginReply() }
            second.clearScene(1)
            withContext(Dispatchers.EDT) {
                assertFalse(first.restorable)
                assertFalse(first.restore())
                assertTrue(second.restorable)
                assertTrue(second.restore())
                assertEquals("Save", host.canvas.scene.title)
                first.beginReply()
            }
            first.clearScene(1)
            withContext(Dispatchers.EDT) {
                host.revision++
                assertFalse(first.restorable)
                assertFalse(first.restore())
                assertTrue(host.canvas.scene.isEmpty)
            }
        }
    }

    fun `test graph analysis combines visible steps with enrichment evidence`() {
        val host = host()
        val graph = requireNotNull(host.result).graph
        host.currentLens = enrichedLens(graph)
        host.canvas.show(requireNotNull(host.currentLens).source())
        host.canvas.add(FlowStart(0))
        host.canvas.toggleCalls(0)
        val chat = FlowChartChatContext(host)
        runChat {
            val found = json(chat.findNodes("Process order", 0, "core", "storage", true))
            val node = found["nodes"].asJsonArray.single().asJsonObject
            assertEquals(0, node["node_id"].asInt)
            assertTrue(node["visible"].asBoolean)

            val path = json(chat.tracePath(1, 0, 1, 3, 3))
            assertEquals(1, path["paths_total"].asInt)
            assertEquals(listOf(1), path["hidden_node_ids"].asJsonArray.map { it.asInt })

            val reach = json(chat.reachability(1, 1))
            val entry = reach["reaching_entry_points"].asJsonArray.single().asJsonObject
            assertEquals(listOf(0, 1), entry["path"].asJsonArray.map { it.asInt })
            assertEquals(
                "storage",
                reach["effects"]
                    .asJsonObject["own"]
                    .asJsonArray
                    .single()
                    .asString,
            )

            val external = json(chat.suggestExternals(1, listOf(0)))["nodes"].asJsonArray.single().asJsonObject
            val storage = external["effects"].asJsonObject["storage"].asJsonObject
            assertFalse(storage["own"].asBoolean)
            assertEquals(1, storage["via_node_ids"].asJsonArray.single().asInt)

            val catalog = json(chat.flowCatalog(1, "Process order", 0))
            val flow = catalog["flows"].asJsonArray.single().asJsonObject
            assertEquals("save-order", flow["id"].asString)
            assertEquals("storage", flow["effects_reached"].asJsonArray.single().asString)
            val map = json(chat.projectMap(0))
            assertEquals(1, map["flows_total"].asInt)
            assertEquals(
                "enrichment",
                map["entry_points"]
                    .asJsonArray
                    .single()
                    .asJsonObject["source"]
                    .asString,
            )

            withContext(Dispatchers.EDT) { host.currentLens = null }
            assertFalse(json(chat.findNodes("save", 0, null, null, null))["semantics_available"].asBoolean)
            assertTrue(json(chat.reachability(1, 1))["entry_point_info"].asString.startsWith("unavailable"))
            assertTrue(json(chat.flowCatalog(1, null, 0))["flows"].asString.startsWith("unavailable"))
        }
    }

    fun `test grouping and expanding call sites share one reply restore point`() {
        val host = host()
        val sites = listOf(CallSite(1, 10), CallSite(1, 20))
        val block = FlowRegionEvidence(0, sites)
        host.canvas.show(requireNotNull(host.currentLens).source(mapOf(0 to sites)))
        host.canvas.add(FlowStart(0))
        val chat = FlowChartChatContext(host)
        runChat {
            withContext(Dispatchers.EDT) { chat.beginReply() }
            chat.groupCalls(1, 0, block.key, listOf(ChartCallGroup(sites.map { it.occurrenceId }, "Store order", null)))
            val key =
                withContext(Dispatchers.EDT) {
                    val region = requireNotNull(host.canvas.chart).regions.single()
                    assertFalse(region.expanded)
                    region.plan.evidence.key
                }
            chat.setRegionExpansion(1, listOf(key), true)
            withContext(Dispatchers.EDT) {
                assertTrue(requireNotNull(host.canvas.chart).regions.single().expanded)
                assertTrue(chat.restore())
                assertTrue(requireNotNull(host.canvas.chart).regions.isEmpty())
            }
        }
    }

    private fun runChat(block: suspend () -> Unit) {
        runWithModalProgressBlocking(ModalTaskOwner.project(project), "Test chart chat") {
            withTimeout(15_000) { block() }
        }
    }

    private suspend fun assertToolError(
        expected: String,
        operation: suspend () -> Unit,
    ) {
        val failure = runCatching { operation() }.exceptionOrNull()
        assertTrue(
            "Expected tool error containing '$expected', got $failure",
            failure is ToolInputException && failure.message.orEmpty().contains(expected),
        )
    }

    private fun graph(path: String): CallGraph {
        val nodes =
            listOf(
                CallGraphNode(0, "save", "Order", "Order.java:2", 0, true, filePath = path),
                CallGraphNode(1, "store", "Order", "Order.java:5", 0, true, filePath = path),
            )
        return CallGraph(nodes, setOf(CallGraphEdge(0, 1)), false)
    }

    private fun host() = TestHost(project, CallGraphResult(graph("/project/src/Order.java"), listOf(null, null)))

    private fun sourceHost(): TestHost {
        val file =
            myFixture.configureByText(
                "Order.java",
                """
                class Order {
                  void save() {
                    store();
                  }
                  void store() {}
                }
                """.trimIndent(),
            ) as PsiJavaFile
        val pointerManager = SmartPointerManager.getInstance(project)
        val pointers =
            file.classes
                .single()
                .methods
                .map { pointerManager.createSmartPsiElementPointer<PsiElement>(it) }
        return TestHost(project, CallGraphResult(graph(file.virtualFile.path), pointers))
    }

    private fun enrichedLens(graph: CallGraph): FlowChartLens {
        val enrichment =
            Enrichment(
                nodes = mapOf(0 to NodeAnnotation(entryPoint = 0.95)),
                heuristics = emptyMap(),
                metrics = emptyMap(),
                edges = emptyMap(),
                domains = emptyList(),
                flows = listOf(Flow("save-order", "Save order", null, 0, listOf(0, 1), graph.edges)),
                groupLabels = emptyMap(),
                visibility = emptyMap(),
                stats = EnrichmentStats(),
                summaries = mapOf(0 to FunctionSummary("Process order", null, FunctionRole.CORE, false)),
                effects = mapOf(0 to Effects(emptySet(), setOf("storage")), 1 to Effects(setOf("storage"), setOf("storage"))),
            )
        return FlowChartLens(EnrichmentSnapshot(graph, EnrichmentInput("test", graph, emptyMap()), enrichment, Path.of("unused")), graph)
    }

    private fun json(text: String) = JsonParser.parseString(text).asJsonObject

    private class TestHost(
        override val project: Project,
        built: CallGraphResult,
    ) : FlowChartHost {
        var currentLens: FlowChartLens? = FlowChartLens(null, built.graph)
        override val canvas = FlowChartCanvas({}, {}).apply { show(requireNotNull(currentLens).source()) }
        override var disposed = false
        override var building = false
        override var result: CallGraphResult? = built
        override var revision = 1
        override val restoreGroup = ChartRestorePoint.Group { revision }
        override val stepsRead = linkedSetOf<Int>()
        override val callSites = mutableMapOf<Int, List<SourceSite>>()
        val cachedFacts = mutableMapOf<Int, SymbolFacts>()
        val reads = mutableListOf<List<Int>>()

        override fun lens(graph: CallGraph) = currentLens

        override fun storeSteps(
            built: CallGraphResult,
            nodes: List<Int>,
            sites: Map<Int, List<SourceSite>>,
            facts: Map<Int, SymbolFacts>,
        ) {
            assertSame(result, built)
            reads += nodes
            stepsRead += nodes
            callSites += sites
            cachedFacts += facts
        }

        override suspend fun playTour(
            name: String,
            beforeChange: () -> Unit,
        ): String = error("No tour requested")
    }
}
