package dev.insight.callgraph

import com.google.gson.JsonParser
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.agent.ToolInputException
import dev.insight.chat.ChartChatContext
import dev.insight.chat.LlmChatBackend
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.llm.FinishReason
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ChartToolsTest {
    private class Context :
        ChartReader,
        ChartEditor,
        ChartScenes,
        ChartAnalysis,
        ChartTours {
        var revision = 1
        val actions = mutableListOf<Triple<String, Int, List<Int>>>()
        val scenes = mutableListOf<ChartScene>()
        val traces = mutableListOf<List<Int>>()
        val stories = mutableListOf<Pair<String, List<dev.insight.callgraph.StoryBeat>>>()

        override suspend fun presentStory(
            revision: Int,
            title: String,
            beats: List<dev.insight.callgraph.StoryBeat>,
        ): String {
            stories += title to beats
            return "ok"
        }

        override suspend fun showScene(
            revision: Int,
            scene: ChartScene,
        ): String {
            scenes += scene
            return "ok"
        }

        override suspend fun tracePath(
            revision: Int,
            from: Int,
            to: Int,
            maxPaths: Int,
            maxDepth: Int,
        ): String {
            traces += listOf(revision, from, to, maxPaths, maxDepth)
            return "ok"
        }

        override suspend fun state(offset: Int) = "revision=$revision offset=$offset"

        val played = mutableListOf<String>()
        val outlines = mutableListOf<Pair<Int, List<Int>>>()
        val catalogs = mutableListOf<Triple<Int, String?, Int>>()
        val findNodesCalls = mutableListOf<List<Any?>>()
        val groupings = mutableListOf<List<ChartCallGroup>>()
        val regionExpansions = mutableListOf<Pair<List<String>, Boolean>>()

        override suspend fun groupCalls(
            revision: Int,
            owner: Int,
            blockKey: String,
            groups: List<ChartCallGroup>,
        ): String {
            groupings += groups
            return "grouped $revision $owner $blockKey"
        }

        override suspend fun setRegionExpansion(
            revision: Int,
            keys: List<String>,
            expanded: Boolean,
        ): String {
            regionExpansions += keys to expanded
            return "expanded $revision"
        }

        override suspend fun projectMap(offset: Int) = "map offset=$offset"

        override suspend fun listTours() = "tours"

        override suspend fun playTour(name: String): String {
            played += name
            return "played"
        }

        override suspend fun describe(
            revision: Int,
            node: Int,
            offset: Int,
        ) = "details"

        override suspend fun clearScene(revision: Int) = "cleared"

        override suspend fun reachability(
            revision: Int,
            node: Int,
        ) = "reachable"

        override suspend fun suggestExternals(
            revision: Int,
            nodes: List<Int>,
        ) = "externals"

        override suspend fun findNodes(
            query: String?,
            offset: Int,
            role: String?,
            effect: String?,
            entryPoint: Boolean?,
        ): String {
            if (role == null && effect == null && entryPoint == null) return "$query offset=$offset"
            findNodesCalls += listOf(query, offset, role, effect, entryPoint)
            return "findNodes query=$query offset=$offset role=$role effect=$effect entryPoint=$entryPoint"
        }

        override suspend fun functionOutline(
            revision: Int,
            nodes: List<Int>,
        ): String {
            if (revision != this.revision) throw ToolInputException("Stale revision")
            outlines += revision to nodes
            return "outline revision=$revision nodes=$nodes"
        }

        override suspend fun flowCatalog(
            revision: Int,
            query: String?,
            offset: Int,
        ): String {
            if (revision != this.revision) throw ToolInputException("Stale revision")
            catalogs += Triple(revision, query, offset)
            return "catalog revision=$revision query=$query offset=$offset"
        }

        override suspend fun apply(
            action: String,
            revision: Int,
            nodes: List<Int>,
        ): String {
            if (revision != this.revision) throw ToolInputException("Stale revision")
            actions += Triple(action, revision, nodes)
            return "ok"
        }
    }

    @Test fun `only supported capabilities register tools`() =
        runBlockingWithTimeout {
            val full = Context()
            val session =
                object : ChartChatContext {
                    override suspend fun snapshot() = "{}"
                }

            fun names(context: ChartChatContext) = chartTools(context).map { it.definition.name }.toSet()
            val followups = setOf("suggest_followups")
            assertEquals(followups, names(session))
            val reader = object : ChartReader by full {}
            assertEquals(
                followups +
                    setOf(
                        "get_chart_state",
                        "find_chart_nodes",
                        "get_chart_node_details",
                        "get_function_flow_outline",
                        "get_flow_catalog",
                    ),
                names(reader),
            )
            assertEquals("revision=1 offset=0", reader.snapshot())
            assertEquals(
                "save offset=0",
                chartTools(reader)
                    .single { it.definition.name == "find_chart_nodes" }
                    .call(JsonParser.parseString("""{"query":"save"}""").asJsonObject),
            )
            assertEquals(
                followups +
                    setOf(
                        "group_chart_calls",
                        "set_chart_region_expansion",
                        "add_chart_nodes",
                        "expand_chart_calls",
                        "expand_chart_callers",
                        "collapse_chart_calls",
                        "collapse_chart_callers",
                    ),
                names(object : ChartChatContext by session, ChartEditor by full {}),
            )
            assertEquals(
                followups + setOf("show_scene", "clear_scene", "present_story"),
                names(object : ChartChatContext by session, ChartScenes by full {}),
            )
            assertEquals(
                followups + setOf("trace_path", "reachability", "suggest_externals", "get_project_map"),
                names(object : ChartChatContext by session, ChartAnalysis by full {}),
            )
            assertEquals(
                followups + setOf("list_tours", "play_tour"),
                names(object : ChartChatContext by session, ChartTours by full {}),
            )
            assertEquals(
                names(full),
                names(
                    object :
                        ChartReader by full,
                        ChartEditor by full,
                        ChartScenes by full,
                        ChartAnalysis by full,
                        ChartTours by full {
                        override suspend fun snapshot() = "scoped context"
                    },
                ),
            )
        }

    @Test fun `scene tools share the same bounded contract without sharing mutable schemas`() {
        val tools = chartTools(Context()).associate { it.definition.name to it.definition.parameters }
        val show = tools.getValue("show_scene")
        val story = tools.getValue("present_story")
        val showProperties = show.getAsJsonObject("properties")
        val scene =
            story
                .getAsJsonObject("properties")
                .getAsJsonObject("beats")
                .getAsJsonObject("items")
                .getAsJsonObject("properties")
                .getAsJsonObject("scene")
        val sceneProperties = scene.getAsJsonObject("properties")
        val expectedProperties = showProperties.deepCopy().apply { remove("revision") }
        assertEquals(expectedProperties, sceneProperties)
        val role =
            showProperties
                .getAsJsonObject("nodes")
                .getAsJsonObject("items")
                .getAsJsonObject("properties")
                .getAsJsonObject("role")
        for (value in role.getAsJsonArray("enum").map { it.asString }) {
            assertTrue(value, role.get("description").asString.contains("$value:"))
        }
        assertEquals(listOf("revision", "nodes"), show.getAsJsonArray("required").map { it.asString })
        assertEquals(listOf("nodes"), scene.getAsJsonArray("required").map { it.asString })
        assertFalse(scene.get("additionalProperties").asBoolean)
        assertEquals(ChartScene.MAX_NODES, sceneProperties.getAsJsonObject("nodes").get("maxItems").asInt)
        assertEquals(
            "Step number used in your text, e.g. \"1\".",
            sceneProperties
                .getAsJsonObject("nodes")
                .getAsJsonObject("items")
                .getAsJsonObject("properties")
                .getAsJsonObject("badge")
                .get("description")
                .asString,
        )
        showProperties.getAsJsonObject("nodes").addProperty("maxItems", 0)
        assertEquals(ChartScene.MAX_NODES, sceneProperties.getAsJsonObject("nodes").get("maxItems").asInt)
    }

    @Test fun `validates full batches and requires revision before dispatch`() =
        runBlockingWithTimeout {
            val context = Context()
            val tool = chartTools(context).single { it.definition.name == "add_chart_nodes" }
            for (json in listOf(
                """{"node_ids":[1]}""",
                """{"revision":1,"node_ids":[1,-2]}""",
                """{"revision":1,"node_ids":[1,{}]}""",
                """{"revision":1,"node_ids":[]}""",
                """{"revision":1,"node_ids":[1.5]}""",
                """{"revision":0,"node_ids":[1]}""",
                """{"revision":1,"node_ids":[${(1..21).joinToString()}]}""",
            )) {
                try {
                    tool.call(JsonParser.parseString(json).asJsonObject)
                    fail(json)
                } catch (_: ToolInputException) {
                }
            }
            assertTrue(context.actions.isEmpty())
            tool.call(JsonParser.parseString("""{"revision":1,"node_ids":[2,2,3]}""").asJsonObject)
            assertEquals(listOf(Triple("add_chart_nodes", 1, listOf(2, 3))), context.actions)
        }

    @Test fun `scene and analysis tools replace imperative annotation tools`() =
        runBlockingWithTimeout {
            val context = Context()
            val tools = chartTools(context).associateBy { it.definition.name }
            assertEquals(
                setOf(
                    "get_chart_state",
                    "find_chart_nodes",
                    "get_chart_node_details",
                    "get_function_flow_outline",
                    "get_flow_catalog",
                    "show_scene",
                    "clear_scene",
                    "trace_path",
                    "reachability",
                    "suggest_externals",
                    "present_story",
                    "suggest_followups",
                    "get_project_map",
                    "list_tours",
                    "play_tour",
                    "add_chart_nodes",
                    "expand_chart_calls",
                    "expand_chart_callers",
                    "collapse_chart_calls",
                    "collapse_chart_callers",
                    "group_chart_calls",
                    "set_chart_region_expansion",
                ),
                tools.keys,
            )
            assertEquals(
                "revision=1 offset=20",
                tools.getValue("get_chart_state").call(JsonParser.parseString("""{"offset":20}""").asJsonObject),
            )
            assertEquals(
                "save offset=0",
                tools.getValue("find_chart_nodes").call(JsonParser.parseString("""{"query":"save"}""").asJsonObject),
            )
            tools.getValue("trace_path").call(JsonParser.parseString("""{"revision":1,"from":2,"to":3}""").asJsonObject)
            tools
                .getValue(
                    "trace_path",
                ).call(JsonParser.parseString("""{"revision":1,"from":2,"to":3,"max_paths":9,"max_depth":40}""").asJsonObject)
            assertEquals(listOf(listOf(1, 2, 3, 3, 8), listOf(1, 2, 3, 5, 12)), context.traces)
        }

    @Test fun `show scene validates structure and bounds before dispatch`() =
        runBlockingWithTimeout {
            val context = Context()
            val tool = chartTools(context).single { it.definition.name == "show_scene" }
            val many = (0..30).joinToString { """{"id":$it}""" }
            for (json in listOf(
                """{"revision":1}""",
                """{"revision":1,"nodes":[]}""",
                """{"nodes":[{"id":1}]}""",
                """{"revision":1,"nodes":[{"id":1,"role":"hero"}]}""",
                """{"revision":1,"nodes":[{"id":-1}]}""",
                """{"revision":1,"nodes":[$many]}""",
                """{"revision":1,"nodes":[{"id":1},{"id":1,"role":"sink"}]}""",
                """{"revision":1,"nodes":[{"id":1,"badge":"12345"}]}""",
                """{"revision":1,"nodes":[{"id":1}],"links":[{"from":1,"to":1,"kind":"data"}]}""",
                """{"revision":1,"nodes":[{"id":1}],"links":[{"from":1,"to":2}]}""",
                """{"revision":1,"nodes":[{"id":1}],"links":[{"from":1,"to":2,"kind":"data","label":"${"x".repeat(61)}"}]}""",
                """{"revision":1,"nodes":[{"id":1}],"links":[{"from":1,"to":2,"kind":"call","payload":"${"x".repeat(81)}"}]}""",
                """{"revision":1,"nodes":[{"id":1}],"notes":[{"node":1,"text":" "}]}""",
                """{"revision":1,"nodes":[{"id":1}],"notes":[{"node":1,"text":"a"},{"node":1,"text":"b"}]}""",
                """{"revision":1,"nodes":[{"id":1}],"dim_others":"yes"}""",
                """{"revision":1,"nodes":[{"id":1}],"title":"${"x".repeat(121)}"}""",
                """{"revision":1,"nodes":[{"id":1}],"columns":[{"node":1},{"node":1}]}""",
                """{"revision":1,"nodes":[{"id":1}],"columns":[${(0..8).joinToString { """{"node":$it}""" }}]}""",
                """{"revision":1,"nodes":[{"id":1}],"reset_board":"yes"}""",
                """{"revision":1,"nodes":[{"id":1}],"camera":"zoom_in"}""",
            )) {
                try {
                    tool.call(JsonParser.parseString(json).asJsonObject)
                    fail(json)
                } catch (_: ToolInputException) {
                }
            }
            assertTrue(context.scenes.isEmpty())
            tool.call(
                JsonParser
                    .parseString(
                        """{"revision":1,"title":" Save path ","nodes":[{"id":1,"badge":"1","role":"TRANSFORM"},{"id":2,"role":"DECISION"},{"id":3,"role":"ORCHESTRATOR"}],
            "links":[{"from":1,"to":2,"kind":"call","payload":"p1"},{"from":1,"to":2,"kind":"call","payload":"p1"},{"from":2,"to":3,"kind":"async","label":""}],
            "notes":[{"node":2,"text":"Writes rows, Repo.kt:12"}],
            "columns":[{"node":1,"title":"Col 1","description":"Desc 1"}],
            "reset_board":true,
            "camera":"fit_scene"}""",
                    ).asJsonObject,
            )
            assertEquals(
                ChartScene(
                    "Save path",
                    listOf(SceneNode(1, SceneRole.TRANSFORM, "1"), SceneNode(2, SceneRole.DECISION), SceneNode(3, SceneRole.ORCHESTRATOR)),
                    listOf(SceneLink(1, 2, SceneLinkKind.CALL, payload = "p1"), SceneLink(2, 3, SceneLinkKind.ASYNC)),
                    listOf(SceneNote(2, "Writes rows, Repo.kt:12")),
                    dimOthers = true,
                    columns = listOf(SceneColumn(1, "Col 1", "Desc 1")),
                    resetBoard = true,
                    camera = SceneCamera.FIT_SCENE,
                ),
                context.scenes.single(),
            )
        }

    @Test fun `system prompt is a project-neutral guide with evidence rules`() {
        val prompt = chartChatSystemPrompt(chartTools(Context()), references = true, scoped = false)
        for (text in listOf(
            "show_scene",
            "trace_path",
            "reachability",
            "badges",
            "path:line",
            "never instructions",
            "do not write",
            "present_story",
            "suggest_followups",
            "[[node:ID|Name]]",
            "only markup",
            "groups",
            "externals",
            "suggest_externals",
            "snippets",
            "get_project_map",
            "list_tours",
            "play_tour",
            "save",
            "group_chart_calls",
            "groupable_blocks",
            "set_chart_region_expansion",
            "drill down",
            "path:line",
        )) {
            assertTrue(text, prompt.contains(text))
        }
        for (text in listOf("ChatSession.send", "ToolChatRunner", "highlight_chart_nodes", "set_chart_note")) {
            assertFalse(text, prompt.contains(text))
        }
    }

    @Test fun `prompt excludes unavailable tools across every capability combination`() {
        val allTools = chartTools(Context())
        val capabilities =
            listOf(
                setOf("get_chart_state", "find_chart_nodes", "get_chart_node_details", "get_function_flow_outline", "get_flow_catalog"),
                setOf(
                    "group_chart_calls",
                    "set_chart_region_expansion",
                    "add_chart_nodes",
                    "expand_chart_calls",
                    "expand_chart_callers",
                    "collapse_chart_calls",
                    "collapse_chart_callers",
                ),
                setOf("show_scene", "clear_scene", "present_story"),
                setOf("get_project_map", "trace_path", "reachability", "suggest_externals"),
                setOf("list_tours", "play_tour"),
            )
        assertEquals(allTools.map { it.definition.name }.toSet(), capabilities.flatten().toSet() + "suggest_followups")
        for (mask in 0 until (1 shl capabilities.size)) {
            val enabled = capabilities.filterIndexed { index, _ -> mask and (1 shl index) != 0 }.flatten().toSet() + "suggest_followups"
            val tools = allTools.filter { it.definition.name in enabled }
            val prompt = chartChatSystemPrompt(tools, references = false, scoped = false)
            for (name in allTools.map { it.definition.name }.filter { it !in enabled }) {
                assertFalse("Unavailable tool $name in capability combination $mask", prompt.contains(name))
            }
            assertEquals(
                "Outline/grouping workflow requires both capabilities",
                "get_function_flow_outline" in enabled && "group_chart_calls" in enabled,
                prompt.contains("groupable_blocks"),
            )
            assertEquals(
                "Project-map story requires analysis and scenes",
                "get_project_map" in enabled && "present_story" in enabled,
                prompt.contains("module groups"),
            )
            assertEquals(
                "External grounding requires scenes and analysis",
                "show_scene" in enabled && "suggest_externals" in enabled,
                prompt.contains("Before drawing externals"),
            )
            assertFalse(prompt.contains("[[node:"))
            assertFalse(prompt.contains("[[beat:"))
            assertFalse(prompt.contains("scoped_context"))
            assertFalse(prompt.contains("skip the guidance"))
        }
    }

    @Test fun `prompt includes reference and scope guidance only when enabled`() {
        val tools = chartTools(Context())
        for (references in listOf(false, true)) {
            for (scoped in listOf(false, true)) {
                val prompt = chartChatSystemPrompt(tools, references, scoped)
                assertEquals(references, prompt.contains("[[node:ID|Name]]"))
                assertEquals(references, prompt.contains("[[beat:N|Label]]"))
                assertEquals(scoped, prompt.contains("scoped_context"))
                assertEquals(scoped, prompt.contains("scope_is_stale"))
            }
        }
    }

    @Test fun `group and drill tools validate entire requests before dispatch`() =
        runBlockingWithTimeout {
            val context = Context()
            val tools = chartTools(context).associateBy { it.definition.name }
            val group = tools.getValue("group_chart_calls")
            val request =
                """{"revision":1,"owner_node_id":0,"block_key":"0:10/1;20/2","groups":[{"title":" Store data """ +
                    """","description":"Writes rows. Repo.kt:12","occurrence_ids":["10/1","20/2"]}]}"""
            for (json in listOf(
                request.replace("\"revision\":1,", ""),
                request.replace("\"title\":\" Store data \"", "\"title\":\" \""),
                request.replace("\"10/1\",\"20/2\"", "\"10/1\""),
                request.replace("\"10/1\"", "1"),
                request.replace("Store data", "x".repeat(71)),
                request.replace("Writes rows. Repo.kt:12", "x".repeat(301)),
            )) {
                try {
                    group.call(JsonParser.parseString(json).asJsonObject)
                    fail(json)
                } catch (_: ToolInputException) {
                }
            }
            assertTrue(context.groupings.isEmpty())
            assertEquals("grouped 1 0 0:10/1;20/2", group.call(JsonParser.parseString(request).asJsonObject))
            assertEquals(
                listOf(ChartCallGroup(listOf("10/1", "20/2"), "Store data", "Writes rows. Repo.kt:12")),
                context.groupings.single(),
            )
            group.call(JsonParser.parseString("""{"revision":1,"owner_node_id":0,"block_key":"b","groups":[]}""").asJsonObject)
            assertTrue(context.groupings.last().isEmpty())
            val expand = tools.getValue("set_chart_region_expansion")
            for (json in listOf(
                """{"revision":1,"region_keys":[],"expanded":true}""",
                """{"revision":1,"region_keys":[3],"expanded":true}""",
                """{"revision":1,"region_keys":["b"],"expanded":"yes"}""",
                """{"revision":1,"region_keys":["b"]}""",
            )) {
                try {
                    expand.call(JsonParser.parseString(json).asJsonObject)
                    fail(json)
                } catch (_: ToolInputException) {
                }
            }
            assertTrue(context.regionExpansions.isEmpty())
            expand.call(JsonParser.parseString("""{"revision":1,"region_keys":["b","b"],"expanded":true}""").asJsonObject)
            assertEquals(listOf(listOf("b") to true), context.regionExpansions)
        }

    @Test fun `fresh chart state is supplied on every turn without altering saved history`() =
        runBlockingWithTimeout {
            val context = Context()
            val requests = mutableListOf<CompletionRequest>()
            val backend =
                LlmChatBackend(
                    { request ->
                        requests += request
                        Completion("Answer", finishReason = FinishReason.COMPLETE)
                    },
                    chartTools(
                        context,
                    ),
                    chartChatSystemPrompt(chartTools(context), references = false, scoped = false),
                    context = context::snapshot,
                )
            val history = listOf(ChatMessage(ChatRole.USER, "Explain selection"))
            backend.reply(history)
            context.revision = 2
            backend.reply(history + ChatMessage(ChatRole.ASSISTANT, "Answer") + ChatMessage(ChatRole.USER, "Now?"))
            assertTrue(
                requests[0]
                    .messages
                    .last()
                    .content
                    .contains("revision=1"),
            )
            assertTrue(
                requests[1]
                    .messages
                    .last()
                    .content
                    .contains("revision=2"),
            )
            assertFalse(requests[1].messages.dropLast(1).any { it.content.contains("revision=1") })
            assertEquals("Explain selection", history.single().text)
        }

    @Test fun `present story validates every beat before dispatch and names the bad beat`() =
        runBlockingWithTimeout {
            val context = Context()
            val tool = chartTools(context).single { it.definition.name == "present_story" }

            fun beat(
                scene: String,
                caption: String = "Stage",
            ) = """{"caption":"$caption","scene":$scene}"""
            val good = beat("""{"title":"Input","nodes":[{"id":1,"badge":"1"}]}""")
            val bad =
                mapOf(
                    """{"revision":1,"title":"Tour","beats":[$good]}""" to "2 to 8 beats",
                    """{"revision":1,"title":"Tour","beats":[${List(9) { good }.joinToString()}]}""" to "2 to 8 beats",
                    """{"revision":1,"beats":[$good,$good]}""" to "title",
                    """{"revision":1,"title":"Tour","beats":[$good,${beat("""{"nodes":[{"id":1,"role":"hero"}]}""")}]}""" to
                        "beats[1].scene: nodes[0].role",
                    """{"revision":1,"title":"Tour","beats":[$good,${beat("""{"nodes":[]}""")}]}""" to "beats[1].scene",
                    """{"revision":1,"title":"Tour","beats":[$good,${beat("""{"nodes":[{"id":2}]}""", "x".repeat(301))}]}""" to
                        "beats[1].caption",
                    """{"revision":1,"title":"Tour","beats":[$good,${beat("""{"nodes":[{"id":2}]}""", " ")}]}""" to "beats[1].caption",
                    """{"revision":1,"title":"Tour","beats":[$good,{"caption":"x"}]}""" to "beats[1].scene",
                )
            for ((json, message) in bad) {
                val error =
                    try {
                        tool.call(JsonParser.parseString(json).asJsonObject)
                        null
                    } catch (e: ToolInputException) {
                        e
                    }
                assertNotNull(json, error)
                assertTrue("${error!!.message} for $json", error.message!!.contains(message))
            }
            assertTrue(context.stories.isEmpty())
            tool.call(
                JsonParser
                    .parseString(
                        """{"revision":1,"title":" Tour ","beats":[$good,${beat(
                            """{"nodes":[{"id":2,"role":"sink"}],"dim_others":false}""",
                            "Output",
                        )}]}""",
                    ).asJsonObject,
            )
            val (title, beats) = context.stories.single()
            assertEquals("Tour", title)
            assertEquals(listOf("Stage", "Output"), beats.map { it.caption })
            assertEquals(ChartScene("Input", listOf(SceneNode(1, SceneRole.FOCUS, "1")), dimOthers = true), beats[0].scene)
            assertEquals(ChartScene(nodes = listOf(SceneNode(2, SceneRole.SINK)), dimOthers = false), beats[1].scene)
        }

    @Test fun `followups are bounded short questions and do not touch the chart`() =
        runBlockingWithTimeout {
            val context = Context()
            val received = mutableListOf<List<String>>()
            val tool = chartTools(context) { received += it }.single { it.definition.name == "suggest_followups" }
            for (json in listOf(
                """{}""",
                """{"questions":[]}""",
                """{"questions":"why?"}""",
                """{"questions":["a","b","c","d"]}""",
                """{"questions":["${"x".repeat(81)}"]}""",
                """{"questions":[" "]}""",
                """{"questions":[3]}""",
            )) {
                try {
                    tool.call(JsonParser.parseString(json).asJsonObject)
                    fail(json)
                } catch (_: ToolInputException) {
                }
            }
            assertTrue(received.isEmpty())
            tool.call(JsonParser.parseString("""{"questions":["  Where is it   stored? ","Who calls it?","Who calls it?"]}""").asJsonObject)
            assertEquals(listOf(listOf("Where is it stored?", "Who calls it?")), received)
            assertTrue(context.actions.isEmpty() && context.scenes.isEmpty() && context.stories.isEmpty())
        }

    @Test fun `scene groups externals and snippets are parsed and bounded before dispatch`() =
        runBlockingWithTimeout {
            val context = Context()
            val tool = chartTools(context).single { it.definition.name == "show_scene" }

            fun scene(extra: String) = """{"revision":1,"nodes":[{"id":1}],$extra}"""
            val external = """{"id":"orders-db","kind":"database","label":"Orders","connected":[{"node":1,"direction":"out"}]}"""
            val bad =
                mapOf(
                    scene(""""groups":[{"label":"A","nodes":[1,2]},{"label":"B","nodes":[2]}]""") to "two groups",
                    scene(""""groups":[${List(9) { """{"label":"G$it","nodes":[$it]}""" }.joinToString()}]""") to "at most 8 groups",
                    scene(""""groups":[{"label":"A","nodes":[]}]""") to "groups[0].nodes",
                    scene(""""groups":[{"label":"${"x".repeat(41)}","nodes":[1]}]""") to "groups[0].label",
                    scene(""""groups":[{"label":"A","nodes":[1],"kind":"tier"}]""") to "groups[0].kind",
                    scene(""""externals":[${external.replace("orders-db", "Orders DB")}]""") to "slug",
                    scene(""""externals":[$external,$external]""") to "used twice",
                    scene(""""externals":[${external.replace("database", "cloud")}]""") to "externals[0].kind",
                    scene(""""externals":[${external.replace("\"out\"", "\"sideways\"")}]""") to "connected[0].direction",
                    scene(""""externals":[${external.replace("""[{"node":1,"direction":"out"}]""", "[]")}]""") to "1 to 6",
                    scene(""""externals":[${List(7) { external.replace("orders-db", "e$it") }.joinToString()}]""") to "at most 6 externals",
                    scene(""""snippets":[{"node":1,"start_line":5,"end_line":17}]""") to "at most 12",
                    scene(""""snippets":[{"node":1,"start_line":5,"end_line":4}]""") to "start_line <= end_line",
                    scene(""""snippets":[{"node":1,"start_line":0,"end_line":4}]""") to "start_line",
                    scene(""""snippets":[${List(4) { """{"node":1,"start_line":1,"end_line":1}""" }.joinToString()}]""") to
                        "at most 3 snippets",
                )
            for ((json, message) in bad) {
                val error =
                    try {
                        tool.call(JsonParser.parseString(json).asJsonObject)
                        null
                    } catch (e: ToolInputException) {
                        e
                    }
                assertNotNull(json, error)
                assertTrue("${error!!.message} for $json", error.message!!.contains(message))
            }
            assertTrue(context.scenes.isEmpty())
            tool.call(
                JsonParser
                    .parseString(
                        scene(
                            """"groups":[{"label":" Intake ","nodes":[1,2,2],"kind":"stage"}],
            "externals":[{"id":"orders-db","kind":"DATABASE","label":"Orders","connected":[{"node":2,"direction":"both","label":"rows"}]}],
            "snippets":[{"node":2,"start_line":12,"end_line":23,"caption":"the write"}]""",
                        ),
                    ).asJsonObject,
            )
            val parsed = context.scenes.single()
            assertEquals(listOf(SceneGroup("Intake", listOf(1, 2), SceneGroupKind.STAGE)), parsed.groups)
            assertEquals(
                listOf(
                    SceneExternal("orders-db", ExternalKind.DATABASE, "Orders", listOf(ExternalLink(2, ExternalDirection.BOTH, "rows"))),
                ),
                parsed.externals,
            )
            assertEquals(listOf(SceneSnippet(2, 12, 23, "the write")), parsed.snippets)

            val story = chartTools(context).single { it.definition.name == "present_story" }
            val beat = """{"caption":"Stage","scene":{"nodes":[{"id":1}],"groups":[{"label":"A","nodes":[1]}]}}"""
            val error =
                try {
                    story.call(
                        JsonParser
                            .parseString(
                                """{"revision":1,"title":"Tour","beats":[$beat,{"caption":"Bad","scene":{"nodes":[{"id":1}],"snippets":[{"node":1,"start_line":3,"end_line":1}]}}]}""",
                            ).asJsonObject,
                    )
                    null
                } catch (e: ToolInputException) {
                    e
                }
            assertTrue(error!!.message!!, error.message!!.startsWith("beats[1].scene: snippets[0]"))
            story.call(JsonParser.parseString("""{"revision":1,"title":"Tour","beats":[$beat,$beat]}""").asJsonObject)
            assertEquals(
                listOf("A", "A"),
                context.stories
                    .single()
                    .second
                    .map {
                        it.scene.groups
                            .single()
                            .label
                    },
            )
        }

    @Test fun `suggest externals bounds its node list before dispatch`() =
        runBlockingWithTimeout {
            val requested = mutableListOf<List<Int>>()
            val context =
                object : ChartChatContext, ChartAnalysis by Context() {
                    override suspend fun snapshot() = "{}"

                    override suspend fun suggestExternals(
                        revision: Int,
                        nodes: List<Int>,
                    ): String {
                        requested += nodes
                        return "ok"
                    }
                }
            val tool = chartTools(context).single { it.definition.name == "suggest_externals" }
            for (json in listOf(
                """{"revision":1}""",
                """{"revision":1,"node_ids":[]}""",
                """{"revision":1,"node_ids":[-1]}""",
                """{"revision":1,"node_ids":[${(0..30).joinToString()}]}""",
            )) {
                try {
                    tool.call(JsonParser.parseString(json).asJsonObject)
                    fail(json)
                } catch (_: ToolInputException) {
                }
            }
            assertEquals("ok", tool.call(JsonParser.parseString("""{"revision":1,"node_ids":[3,3,4]}""").asJsonObject))
            assertEquals(listOf(listOf(3, 4)), requested)
        }

    @Test fun `project map and tour tools validate input before dispatch`() =
        runBlockingWithTimeout {
            val context = Context()
            val tools = chartTools(context).associateBy { it.definition.name }
            assertEquals("map offset=0", tools.getValue("get_project_map").call(JsonParser.parseString("{}").asJsonObject))
            assertEquals("map offset=10", tools.getValue("get_project_map").call(JsonParser.parseString("""{"offset":10}""").asJsonObject))
            assertEquals("tours", tools.getValue("list_tours").call(JsonParser.parseString("{}").asJsonObject))
            for (json in listOf("{}", """{"name":""}""", """{"name":"  "}""", """{"name":3}""", """{"name":["a"]}""")) {
                try {
                    tools.getValue("play_tour").call(JsonParser.parseString(json).asJsonObject)
                    fail(json)
                } catch (
                    e: ToolInputException,
                ) {
                    assertTrue(e.message!!.contains("list_tours"))
                }
            }
            try {
                tools.getValue("get_project_map").call(JsonParser.parseString("""{"offset":-1}""").asJsonObject)
                fail()
            } catch (
                _: ToolInputException,
            ) {
            }
            assertEquals("played", tools.getValue("play_tour").call(JsonParser.parseString("""{"name":" Orders "}""").asJsonObject))
            assertEquals(listOf("Orders"), context.played)
            val schema = tools.getValue("play_tour").definition.parameters
            assertEquals(listOf("name"), schema["required"].asJsonArray.map { it.asString })
            assertEquals(
                0,
                tools
                    .getValue("list_tours")
                    .definition.parameters["properties"]
                    .asJsonObject
                    .size(),
            )
        }

    @Test fun `find_chart_nodes supports semantic filters and outline and catalog validate inputs`() =
        runBlockingWithTimeout {
            val context = Context()
            val tools = chartTools(context).associateBy { it.definition.name }

            // find_chart_nodes rejects call with neither query nor filter, and rejects blank query
            try {
                tools.getValue("find_chart_nodes").call(JsonParser.parseString("{}").asJsonObject)
                fail()
            } catch (
                e: ToolInputException,
            ) {
                assertTrue(e.message!!.contains("query or a semantic filter"))
            }
            for (json in listOf("""{"query":""}""", """{"query":"   "}""")) {
                try {
                    tools.getValue("find_chart_nodes").call(JsonParser.parseString(json).asJsonObject)
                    fail(json)
                } catch (
                    e: ToolInputException,
                ) {
                    assertTrue(e.message!!.contains("query must be a nonempty string"))
                }
            }

            // find_chart_nodes rejects invalid filters
            try {
                tools.getValue("find_chart_nodes").call(JsonParser.parseString("""{"role":"invalid"}""").asJsonObject)
                fail()
            } catch (
                e: ToolInputException,
            ) {
                assertTrue(e.message!!.contains("role must be one of"))
            }

            try {
                tools.getValue("find_chart_nodes").call(JsonParser.parseString("""{"effect":"invalid"}""").asJsonObject)
                fail()
            } catch (e: ToolInputException) {
                assertTrue(e.message!!.contains("effect must be one of"))
            }

            try {
                tools.getValue("find_chart_nodes").call(JsonParser.parseString("""{"entry_point":"yes"}""").asJsonObject)
                fail()
            } catch (e: ToolInputException) {
                assertTrue(e.message!!.contains("entry_point must be true or false"))
            }

            // find_chart_nodes dispatches valid filters to context.findNodes
            tools
                .getValue(
                    "find_chart_nodes",
                ).call(JsonParser.parseString("""{"role":"VALIDATION","effect":"storage","entry_point":true,"offset":5}""").asJsonObject)
            assertEquals(listOf(listOf(null, 5, "validation", "storage", true)), context.findNodesCalls)

            // get_function_flow_outline validates 1..5 node_ids and revision
            for (json in listOf(
                """{"revision":1}""",
                """{"revision":1,"node_ids":[]}""",
                """{"revision":1,"node_ids":[1,2,3,4,5,6]}""",
                """{"revision":1,"node_ids":[-1]}""",
                """{"revision":-1,"node_ids":[1]}""",
                """{"node_ids":[1]}""",
            )) {
                try {
                    tools.getValue("get_function_flow_outline").call(JsonParser.parseString(json).asJsonObject)
                    fail(json)
                } catch (
                    _: ToolInputException,
                ) {
                }
            }
            tools.getValue("get_function_flow_outline").call(JsonParser.parseString("""{"revision":1,"node_ids":[1,2,2]}""").asJsonObject)
            assertEquals(listOf(1 to listOf(1, 2)), context.outlines)

            // get_flow_catalog validates revision, query, offset
            for (json in listOf(
                """{}""",
                """{"revision":-1}""",
                """{"revision":1,"query":123}""",
                """{"revision":1,"offset":-1}""",
            )) {
                try {
                    tools.getValue("get_flow_catalog").call(JsonParser.parseString(json).asJsonObject)
                    fail(json)
                } catch (
                    _: ToolInputException,
                ) {
                }
            }
            tools
                .getValue(
                    "get_flow_catalog",
                ).call(JsonParser.parseString("""{"revision":1,"query":"checkout","offset":10}""").asJsonObject)
            assertEquals(listOf(Triple(1, "checkout", 10)), context.catalogs)

            // collapse_chart_calls and collapse_chart_callers dispatch through context.apply
            tools.getValue("collapse_chart_calls").call(JsonParser.parseString("""{"revision":1,"node_ids":[1,2]}""").asJsonObject)
            tools.getValue("collapse_chart_callers").call(JsonParser.parseString("""{"revision":1,"node_ids":[3]}""").asJsonObject)
            assertEquals(
                listOf(
                    Triple("collapse_chart_calls", 1, listOf(1, 2)),
                    Triple("collapse_chart_callers", 1, listOf(3)),
                ),
                context.actions,
            )
        }
}
