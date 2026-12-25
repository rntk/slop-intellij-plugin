package dev.insight.codereview

import com.google.gson.JsonObject
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.ChatRole
import dev.insight.agent.ChatTool
import dev.insight.llm.Completion
import dev.insight.llm.LlmRole
import dev.insight.llm.LlmTool
import dev.insight.model.CodeFile
import dev.insight.review.ui.CodeHeatmapDocumentPanel
import dev.insight.review.ui.HeatScores
import dev.insight.testing.descendants
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import javax.swing.JLabel

@Suppress("ktlint:standard:function-naming")
class CodeHeatmapViewTest : BasePlatformTestCase() {
    private fun codeFile(
        path: String,
        text: String,
    ) = CodeFile(path, "/root/$path", text)

    private fun click(
        canvas: CodeHeatmapDocumentPanel,
        x: Int,
        y: Int,
    ) {
        for (id in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED)) {
            canvas.dispatchEvent(
                MouseEvent(
                    canvas,
                    id,
                    0,
                    MouseEvent.BUTTON1_DOWN_MASK.takeIf {
                        id == MouseEvent.MOUSE_PRESSED
                    } ?: 0,
                    x,
                    y,
                    1,
                    false,
                    MouseEvent.BUTTON1,
                ),
            )
        }
    }

    fun `test clicking code or histogram focuses the block at reading zoom in place and Back returns`() {
        val code = (1..150).joinToString("\n") { "line $it" }
        val block = HeatBlock("B.txt", "/root/B.txt", "target", null, 70..75, "target")
        val files =
            listOf(
                HeatFile("A.txt", "/root/A.txt", (1..10).joinToString("\n") { "line $it" }, emptyList()),
                HeatFile(block.filePath, block.absolutePath, code, listOf(block)),
            )
        val canvas = CodeHeatmapDocumentPanel(null, null) {}.apply { animated = false }
        try {
            canvas.setSize(600, 900)
            canvas.setFiles(files)
            canvas.applyScores(HeatScores(scores = mapOf(block.id to 0.9)))
            val selected = mutableListOf<HeatBlock>()
            canvas.selected = { selected += it }
            val bounds = canvas.blockBounds(block)!!
            for (clickHistogram in listOf(false, true)) {
                canvas.zoomTo(0.4)
                val start = canvas.camera
                // Click one line into the block, in the code or on its histogram bar.
                val documentX = if (clickHistogram) bounds.x + bounds.width + 40.0 else bounds.x + 30.0
                val documentY = bounds.y + 20.0
                val screen =
                    start.toScreen(
                        java.awt.geom.Point2D
                            .Double(documentX, documentY),
                    )
                assertTrue("$screen", screen.y in 0.0..700.0)
                click(canvas, screen.x.toInt(), screen.y.toInt())

                val focused = canvas.camera
                assertEquals(DeepTopicsZoom.FOCUS, focused.zoom)
                // The block fits, so the line that was clicked stays at the same height on screen while it grows.
                val clicked = start.toDocument(java.awt.Point(screen.x.toInt(), screen.y.toInt()))
                assertEquals(screen.y.toInt().toDouble(), focused.toScreen(clicked).y, 0.01)
                assertEquals(listOf(block), selected.distinct())

                canvas.back()
                assertEquals(start, canvas.camera)
                assertFalse(canvas.hasReturnPoint)
            }
        } finally {
            canvas.dispose()
        }
    }

    fun `test plain wheel scrolls and ctrl wheel zooms around the pointer`() {
        val code = (1..300).joinToString("\n") { "line $it" }
        val canvas = CodeHeatmapDocumentPanel(null, null) {}.apply { animated = false }
        try {
            canvas.setSize(600, 300)
            canvas.setFiles(listOf(HeatFile("A.txt", "/root/A.txt", code, emptyList())))
            canvas.dispatchEvent(
                java.awt.event.MouseWheelEvent(
                    canvas,
                    MouseEvent.MOUSE_WHEEL,
                    0,
                    0,
                    100,
                    100,
                    0,
                    false,
                    java.awt.event.MouseWheelEvent.WHEEL_UNIT_SCROLL,
                    3,
                    2,
                ),
            )
            assertTrue(canvas.camera.y > 0)
            val before = canvas.camera
            val pointer = java.awt.Point(200, 150)
            val under = before.toDocument(pointer)
            canvas.dispatchEvent(
                java.awt.event.MouseWheelEvent(
                    canvas,
                    MouseEvent.MOUSE_WHEEL,
                    0,
                    MouseEvent.CTRL_DOWN_MASK,
                    pointer.x,
                    pointer.y,
                    0,
                    false,
                    java.awt.event.MouseWheelEvent.WHEEL_UNIT_SCROLL,
                    3,
                    1,
                ),
            )
            assertTrue(canvas.camera.zoom < before.zoom)
            val after = canvas.camera.toDocument(pointer)
            assertEquals(under.x, after.x, 0.01)
            assertEquals(under.y, after.y, 0.01)
        } finally {
            canvas.dispose()
        }
    }

    fun `test asking scores every block, sorts files by their best block and jumps to hits`() {
        var asked = 0
        val view = CodeHeatmapView(null, decisions = { retryDecisions { asked += it } })
        Disposer.register(testRootDisposable, view)
        view.updateFiles(
            listOf(
                codeFile("A.txt", "alpha\nbeta\ngamma\ndelta"),
                codeFile("B.txt", "retry once\nretry twice\nretry again"),
            ),
        )
        waitFor { view.files.size == 2 }
        view.ask("Where are retries?")
        waitFor { !view.isRunning() && asked == 2 }

        val panel = descendants(view.component).filterIsInstance<CodeHeatmapDocumentPanel>().single()
        assertEquals(listOf("B.txt", "A.txt"), panel.files.map { it.filePath })
        val status = descendants(view.component).filterIsInstance<JLabel>().single { it.name == "code-heatmap-status" }.text
        assertTrue(status, "1 of 2 blocks ≥ 50%" in status)

        // Asking again reuses the cached answers.
        view.ask("Where are  retries?")
        waitFor { !view.isRunning() }
        assertEquals(2, asked)

        view.board.jump(1)
        val jumped = descendants(view.component).filterIsInstance<JLabel>().single { it.name == "code-heatmap-status" }.text
        assertTrue(jumped, "hit 1" in jumped)
    }

    fun `test stopping during extraction extracts the same files again on the next update`() {
        val view = CodeHeatmapView(null, decisions = { null })
        Disposer.register(testRootDisposable, view)
        val files = listOf(codeFile("A.txt", "alpha\nbeta\ngamma\ndelta"))
        view.updateFiles(files)
        // The result can only arrive through the EDT, which this test still holds.
        assertTrue(view.board.run.isLoading)

        view.stop()
        assertFalse(view.board.run.isLoading)
        assertTrue(view.files.isEmpty())

        view.updateFiles(files)
        assertTrue(view.board.run.isLoading)
        waitFor { view.files.size == 1 }
        assertFalse(view.board.run.isLoading)
    }

    fun `test opening chat for a scored block shows and sends its score and query`() {
        val seenSystemPrompts = mutableListOf<String>()
        val fakeReadTool =
            object : ChatTool {
                override val definition = LlmTool("read_file", "Read lines", JsonObject())

                override suspend fun call(arguments: JsonObject): String = "1 | retry()"
            }
        val view =
            CodeHeatmapView(
                project = project,
                decisions = { retryDecisions() },
                completion = {
                    { request ->
                        seenSystemPrompts += request.messages.first { it.role == LlmRole.SYSTEM }.content
                        Completion("This block retries on failure, matching your query.")
                    }
                },
                chatTools = { listOf(fakeReadTool) },
            )
        Disposer.register(testRootDisposable, view)
        view.component.setSize(1000, 700)
        view.updateFiles(
            listOf(
                codeFile("A.kt", "fun alpha() {\n    println(1)\n    println(2)\n}"),
                codeFile("B.kt", "fun retryLoop() {\n    retryOnce()\n    retryTwice()\n}"),
            ),
        )
        waitFor { view.files.isNotEmpty() }
        view.ask("Where are retries?")
        waitFor { !view.isRunning() }

        val targetBlock =
            view.files
                .first { it.filePath == "B.kt" }
                .blocks
                .first()
        view.board.openChat(targetBlock)
        assertTrue(view.board.chat.isOpen)
        assertEquals(targetBlock.key, view.board.chat.shownKey)

        val scorePill =
            descendants(view.component)
                .filterIsInstance<JLabel>()
                .single { it.name == "code-heatmap-chat-score" }
        assertEquals("90%", scorePill.text)

        val queryLabel =
            descendants(view.component)
                .filterIsInstance<JLabel>()
                .single { it.name == "code-heatmap-chat-query" }
        assertTrue(queryLabel.text.contains("Where are retries?"))

        val window = view.board.chat.window()!!
        window.send("Why did this score 90%?")
        waitFor {
            view.board.chat
                .activeSession()
                ?.messages
                ?.any { it.role == ChatRole.ASSISTANT } == true
        }

        assertEquals(1, seenSystemPrompts.size)
        assertTrue(seenSystemPrompts.single().contains("heatmap_query: Where are retries?"))
        assertTrue(seenSystemPrompts.single().contains("relevance_score: 90%"))
    }

    fun `test clicking inline chat icon beside histogram bar opens chat for that block`() {
        val code = (1..40).joinToString("\n") { "line $it" }
        val block = HeatBlock("A.txt", "/root/A.txt", "target", null, 5..15, "target")
        val files = listOf(HeatFile(block.filePath, block.absolutePath, code, listOf(block)))
        val chatted = mutableListOf<HeatBlock>()
        val canvas =
            CodeHeatmapDocumentPanel(
                null,
                null,
                onChat = { chatted += it },
            ) {}.apply { animated = false }
        try {
            canvas.setSize(700, 600)
            canvas.setFiles(files)
            canvas.applyScores(HeatScores(scores = mapOf(block.id to 0.85), current = block.key))

            val img = BufferedImage(700, 600, BufferedImage.TYPE_INT_ARGB)
            val g2 = img.createGraphics()
            try {
                canvas.paint(g2)
            } finally {
                g2.dispose()
            }

            val buttonRect = canvas.chatButtonBounds(block)!!
            click(canvas, buttonRect.centerX.toInt(), buttonRect.centerY.toInt())
            assertEquals(listOf(block), chatted)
        } finally {
            canvas.dispose()
        }
    }

    fun `test chatTargets drops removed blocks and refreshes surviving entries on scope change`() {
        val view = CodeHeatmapView(project, decisions = { error("No decisions") })
        Disposer.register(testRootDisposable, view)
        val fileA = codeFile("A.txt", "alpha\nbeta\ngamma\ndelta")
        val fileB = codeFile("B.txt", "one\ntwo\nthree\nfour")
        view.updateFiles(listOf(fileA, fileB), "Scope 1")
        waitFor { view.files.size == 2 }

        val blockA =
            view.files
                .first { it.filePath == "A.txt" }
                .blocks
                .first()
        val blockB =
            view.files
                .first { it.filePath == "B.txt" }
                .blocks
                .first()
        view.board.openChat(blockA)
        view.board.openChat(blockB)
        assertEquals(setOf(blockA.key, blockB.key), view.board.chat.targetKeys())
        val oldFileA =
            view.board.chat
                .target(blockA.key)!!
                .file

        // Replace scope: B.txt is removed, A.txt has new content (and a new HeatFile instance).
        val fileAUpdated = codeFile("A.txt", "alpha2\nbeta2\ngamma2\ndelta2")
        view.updateFiles(listOf(fileAUpdated), "Scope 2")
        waitFor { view.files.size == 1 && view.files.single().text == "alpha2\nbeta2\ngamma2\ndelta2" }

        assertEquals(setOf(blockA.key), view.board.chat.targetKeys())
        assertNotSame(
            oldFileA,
            view.board.chat
                .target(blockA.key)!!
                .file,
        )
        assertEquals(
            "alpha2\nbeta2\ngamma2\ndelta2",
            view.board.chat
                .target(blockA.key)!!
                .file.text,
        )
    }

    fun `test closeChat, scope change, and setError clear dockTarget and chatTargets`() {
        val view =
            CodeHeatmapView(
                project = project,
                decisions = { error("No decisions") },
                completion = { { _ -> Completion("Reply") } },
            )
        Disposer.register(testRootDisposable, view)
        view.updateFiles(listOf(codeFile("A.txt", "alpha\nbeta\ngamma\ndelta")), "Scope 1")
        waitFor { view.files.size == 1 }

        val blockA =
            view.files
                .single()
                .blocks
                .first()
        view.board.openChat(blockA)
        assertEquals(
            blockA.key,
            view.board.chat
                .dockTarget()
                ?.block
                ?.key,
        )
        view.board.chat
            .window()!!
            .send("Hi")
        waitFor {
            view.board.chat
                .activeSession()
                ?.messages
                ?.any { it.role == ChatRole.ASSISTANT } == true
        }

        view.board.chat.close()
        assertFalse(view.board.chat.isOpen)
        assertNull("closeChat should clear dock currentTarget", view.board.chat.dockTarget())

        view.board.openChat(blockA)
        assertEquals(
            blockA.key,
            view.board.chat
                .dockTarget()
                ?.block
                ?.key,
        )
        assertTrue(
            view.board.chat
                .activeSession()!!
                .messages
                .any { it.role == ChatRole.ASSISTANT },
        )

        view.updateFiles(listOf(codeFile("B.txt", "one\ntwo\nthree\nfour")), "Scope 2")
        waitFor { view.files.singleOrNull()?.filePath == "B.txt" }
        assertFalse(view.board.chat.isOpen)
        assertNull("scope change removing docked block should clear dockTarget", view.board.chat.dockTarget())
        assertTrue(
            view.board.chat
                .targetKeys()
                .isEmpty(),
        )

        val blockB =
            view.files
                .single()
                .blocks
                .first()
        view.board.openChat(blockB)
        assertEquals(setOf(blockB.key), view.board.chat.targetKeys())
        assertNotNull(view.board.chat.dockTarget())

        view.setError("Load failed")
        assertTrue(
            "setError should clear chatTargets",
            view.board.chat
                .targetKeys()
                .isEmpty(),
        )
        assertNull("setError should clear dockTarget", view.board.chat.dockTarget())
    }

    fun `test showing extracted files does not read their text again`() {
        val sample = "alpha\nbeta\ngamma\ndelta"
        var reads = 0
        val file =
            deferredCodeFile("A.txt", sample, "/root/A.txt", fileTypeName = null) {
                reads++
                sample
            }
        val heatFile = heatFiles(deepTopicExtraction(file, null, null, null).units).single()
        // Evicted from the text cache before the board is shown.
        file.dropText()
        val readsBefore = reads
        val canvas = CodeHeatmapDocumentPanel(null, null) {}.apply { animated = false }
        try {
            canvas.setFiles(listOf(heatFile))
            assertNotNull(canvas.blockBounds(heatFile.blocks.first()))
            assertEquals(readsBefore, reads)
            assertNull("The text is handed over only once", heatFile.takeExtractedText())
        } finally {
            canvas.dispose()
        }
    }

    fun `test unavailable HeatFile does not throw on location lookup, setFiles, or search`() {
        // 1. Succeeds during setFiles, then throws on any subsequent read.
        var failA = false
        val blockA = HeatBlock("A.kt", "/root/A.kt", "fn", null, 1..2, "fn-a")
        val textA = "fun fn() { return 1234567890 }\n}"
        val fileA =
            HeatFile("A.kt", "/root/A.kt", listOf(blockA), "fp-a") {
                if (failA) throw IllegalStateException("A.kt changed")
                textA
            }
        val canvas =
            CodeHeatmapDocumentPanel(project, null, onChat = { error("Unavailable block was clicked") }) {}.apply {
                animated =
                    false
            }
        try {
            canvas.setSize(600, 400)
            canvas.setFiles(listOf(fileA))
            failA = true
            val bounds = canvas.blockBounds(blockA)!!
            val loc =
                (40..160 step 10).firstNotNullOfOrNull { dx ->
                    val screen =
                        canvas.camera.toScreen(
                            java.awt.geom.Point2D
                                .Double(bounds.x + dx.toDouble(), bounds.y + 8.0),
                        )
                    canvas.locationAt(java.awt.Point(screen.x.toInt(), screen.y.toInt()))
                }
            assertNotNull("Expected rendered text to satisfy locationAt without re-reading disk", loc)
            assertEquals(textA, loc!!.text)

            // 2. Already unavailable before setFiles.
            val blockB = HeatBlock("B.kt", "/root/B.kt", "gone", null, 1..1, "fn-b")
            val fileB =
                HeatFile("B.kt", "/root/B.kt", listOf(blockB), "fp-b") {
                    throw IllegalStateException("B.kt changed or became unavailable.")
                }
            canvas.setFiles(listOf(fileB))
            assertNull(canvas.blockBounds(blockB))
            val boundsB = canvas.fileBounds(fileB.absolutePath, 1..1)!!
            canvas.applyScores(HeatScores(scores = mapOf(blockB.id to 0.85), current = blockB.key))
            val graphics = BufferedImage(600, 400, BufferedImage.TYPE_INT_ARGB).createGraphics()
            try {
                canvas.paint(graphics)
                assertNull(canvas.chatButtonBounds(blockB))
            } finally {
                graphics.dispose()
            }
            for (dx in 40..200 step 10) {
                val screen =
                    canvas.camera.toScreen(
                        java.awt.geom.Point2D
                            .Double(boundsB.x + dx.toDouble(), boundsB.y + 8.0),
                    )
                val pointB = java.awt.Point(screen.x.toInt(), screen.y.toInt())
                assertNull("Unavailable file must not treat error message as source text", canvas.locationAt(pointB))
            }

            val results = kotlinx.coroutines.runBlocking { searchHeatBoard(listOf(fileB), "anything") }
            assertTrue(results.isEmpty())
        } finally {
            canvas.dispose()
        }
    }
}
