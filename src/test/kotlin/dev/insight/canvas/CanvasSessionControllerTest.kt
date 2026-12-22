package dev.insight.canvas

import com.google.gson.JsonObject
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.ui.OnePixelSplitter
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.agent.ProjectSandbox
import dev.insight.agent.ToolCallEvent
import dev.insight.llm.Completion
import dev.insight.llm.FinishReason
import dev.insight.review.CARD_LINK_PREFIX
import dev.insight.review.ui.LinkedTextPane
import dev.insight.ui.layoutZoomContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import java.awt.Container
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.nio.file.Files
import javax.swing.JLabel

class CanvasSessionControllerTest : LightJavaCodeInsightFixtureTestCase() {
    private val source =
        """
        class Flow {
            void entry() {
                helper();
            }
            void helper() {
                int x = 1;
            }
        }
        """.trimIndent()

    private fun sessionFile(
        file: PsiFile,
        session: CanvasSession? = null,
    ): CanvasSessionFile {
        val opened = runInCanvasBackground { openCanvasSessionFile(project, file.virtualFile, store = null) }
        assertNotNull("The file must be shown", opened)
        session?.let { opened!!.session = it }
        return opened!!
    }

    private fun controller(
        file: PsiFile,
        session: CanvasSession,
    ): CanvasSessionController {
        val opened = sessionFile(file)
        return CanvasSessionController(project, file.virtualFile, opened.exploration, opened.root, CanvasSessionModel(session))
            .also { Disposer.register(testRootDisposable, it) }
    }

    private fun CanvasSessionController.link(
        source: CanvasSource,
        name: String,
    ): Pair<CanvasLink, Int> {
        for (link in source.links) {
            val target = link.targets.firstOrNull { node(it)?.name?.substringBefore('(') == name } ?: continue
            return link to target
        }
        error("No link to $name among ${source.links.map { it.targets.map { id -> node(id)?.name } }}")
    }

    private fun CanvasSessionController.open(
        parentId: String,
        name: String,
    ): CanvasCard {
        val (link, target) = link(source(parentId)!!, name)
        return runInCanvasBackground { openSymbol(parentId, link.range.first, link.range.last + 1, target) }
    }

    fun testSelectionSearchFindsFilesAndSourceAndOpensAnAttachmentFromTheSelection() {
        val file = myFixture.addFileToProject("Reader.java", "class Reader { String name = \"sample-config.txt\"; }")
        val target = myFixture.addFileToProject("docs/sample-config.txt", "Sample configuration")
        val mention = myFixture.addFileToProject("docs/guide.md", "Guide\nUse SAMPLE-CONFIG.TXT here.")
        val canvas = controller(file, sessionFile(file).session)
        val sandbox = ProjectSandbox(project) { file.virtualFile.parent }

        val matches =
            runInCanvasBackground {
                canvas.loadRoot()
                findCanvasSelectionMatches(sandbox, "sample-config.txt", file.virtualFile, 0..0)
            }

        assertEquals(target.virtualFile, matches.first().file)
        assertNull(matches.first().line)
        val occurrence = matches.single { it.line != null }
        assertEquals(mention.virtualFile, occurrence.file)
        assertEquals(1, occurrence.line)
        assertEquals(4, occurrence.column)
        val fuzzy = runInCanvasBackground { findCanvasSelectionMatches(sandbox, "samcon", null, null) }
        assertTrue(fuzzy.any { it.file == target.virtualFile && it.line == null })

        val start = canvas.source(CANVAS_ROOT)!!.text.indexOf("sample-config.txt")
        val end = start + "sample-config.txt".length
        val card = runInCanvasBackground { canvas.openOrAttachFile(CANVAS_ROOT, start, end, matches.first().file) }
        assertEquals(CardKind.ATTACHMENT, card.kind)
        assertEquals(CANVAS_ROOT, card.parentId)
        assertEquals(CardAnchor(start, end, 0), card.anchor)
        assertEquals("Sample configuration", canvas.source(card.id)?.text)
    }

    fun testPlainMarkdownFileOpensAsCanvasRootWithContextSelectionExpandLinkingAndRefresh() {
        val docText = "# Canvas Session\n\nSee `Helper.java` and `docs/other.md`.\n"
        val mdFile = myFixture.addFileToProject("flows/canvas-session.md", docText)
        val helperFile = myFixture.addFileToProject("Helper.java", "class Helper { void help() {} }")
        val otherMd = myFixture.addFileToProject("docs/other.md", "Other notes\n")

        val opened = runInCanvasBackground { openCanvasSessionFile(project, mdFile.virtualFile, store = null) }!!
        assertNull(opened.root)

        val model = CanvasSessionModel(opened.session)
        val canvas = CanvasSessionController(project, mdFile.virtualFile, opened.exploration, opened.root, model)
        Disposer.register(testRootDisposable, canvas)

        val rootSource = runInCanvasBackground { canvas.loadRoot() }
        assertEquals(docText, rootSource.text)
        assertNull(rootSource.notice)

        val rootContext = canvasChainContext(model.session, CANVAS_ROOT, rootSource)
        assertTrue(rootContext, rootContext.contains("# Canvas Session"))
        val boardContext = canvasBoardContext(model.session, CanvasViewState())
        assertTrue(boardContext, boardContext.contains("flows/canvas-session.md"))

        val selStart = docText.indexOf("Helper.java")
        val selEnd = selStart + "Helper.java".length
        val selection = canvas.openSelection(CANVAS_ROOT, selStart, selEnd)!!
        runInCanvasBackground { canvas.expandToFile(selection.id) }
        assertTrue(model.card(selection.id)!!.wholeFile)
        assertEquals(docText, canvas.source(selection.id)?.text)

        val codeCard =
            runInCanvasBackground { canvas.openOrAttachFile(CANVAS_ROOT, selStart, selEnd, helperFile.virtualFile, CardOpenedBy.LLM) }
        assertEquals(CardKind.SYMBOL, codeCard.kind)
        assertTrue(codeCard.wholeFile)
        assertEquals(CardOpenedBy.LLM, codeCard.openedBy)

        val mdStart = docText.indexOf("docs/other.md")
        val mdEnd = mdStart + "docs/other.md".length
        val mdCard = runInCanvasBackground { canvas.openOrAttachFile(CANVAS_ROOT, mdStart, mdEnd, otherMd.virtualFile, CardOpenedBy.LLM) }
        assertEquals(CardKind.ATTACHMENT, mdCard.kind)
        assertEquals(CardOpenedBy.LLM, mdCard.openedBy)
        assertEquals("Other notes\n", canvas.source(mdCard.id)?.text)

        val updatedDocText = "# Canvas Session\n\nUpdated: see `Helper.java` and `docs/other.md`.\n"
        WriteCommandAction.runWriteCommandAction(project) {
            val doc = PsiDocumentManager.getInstance(project).getDocument(mdFile)!!
            doc.setText(updatedDocText)
            PsiDocumentManager.getInstance(project).commitDocument(doc)
        }
        val refreshed = runInCanvasBackground { canvas.refresh() }
        assertEquals(updatedDocText, refreshed.text)
        assertEquals(updatedDocText, canvas.source(selection.id)?.text)
        assertEquals("class Helper { void help() {} }", canvas.source(codeCard.id)?.text)
    }

    fun testSourceIsAvailableToListenersRegisteredBeforeTheController() {
        val file = myFixture.configureByText("Flow.java", source)
        val opened = sessionFile(file)
        val model = CanvasSessionModel(opened.session)
        lateinit var canvas: CanvasSessionController
        val observed = mutableListOf<CanvasSource?>()
        Disposer.register(
            testRootDisposable,
            model.subscribe { change ->
                if (change is CanvasChange.CardOpened) observed += canvas.source(change.card.id)
            },
        )
        canvas = CanvasSessionController(project, file.virtualFile, opened.exploration, opened.root, model)
        Disposer.register(testRootDisposable, canvas)
        runInCanvasBackground { canvas.loadRoot() }

        val entry = canvas.open(CANVAS_ROOT, "entry")
        assertEquals(entry.id, canvas.open(CANVAS_ROOT, "entry").id)
        assertEquals(1, observed.size)
        assertEquals(entry.text, observed.single()?.text)
    }

    fun testDirectoryCanvasLinksRelatedFilesAndKeepsStandaloneFilesOnRestore() {
        val a = myFixture.addFileToProject("scope/A.java", "class A { void run() { B.help(); } }")
        myFixture.addFileToProject("scope/B.java", "class B { static void help() {} }")
        myFixture.addFileToProject("scope/nested/Isolated.java", "class Isolated {}")
        myFixture.addFileToProject("scope/notes.txt", "Notes for the directory")
        myFixture.addFileToProject("Outside.java", "class Outside { void run() { B.help(); } }")
        val directory = a.virtualFile.parent
        val opened = runInCanvasBackground { openCanvasSessionFile(project, directory, store = null) }!!
        val services = CanvasSessionServices(null, { error("No summary requested") }) { _, _ -> error("No chat requested") }
        val panel = CanvasSessionPanel(project, opened, opened.session, services) {}
        val saved =
            try {
                PlatformTestUtil.waitWithEventsDispatching("The directory should open", { panel.ready }, 30)
                val cards =
                    panel.model.cards
                        .drop(1)
                        .associateBy { it.title }
                assertEquals(setOf("A.java", "B.java", "Isolated.java", "notes.txt"), cards.keys)
                assertEquals(cards.getValue("A.java").id, cards.getValue("B.java").parentId)
                assertEquals(CANVAS_ROOT, cards.getValue("Isolated.java").parentId)
                assertEquals(CANVAS_ROOT, cards.getValue("notes.txt").parentId)
                assertEquals("Notes for the directory", panel.controller.source(cards.getValue("notes.txt").id)?.text)
                assertEquals(cards.size + 1, panel.cardViews.size)
                panel.model.session
            } finally {
                Disposer.dispose(panel)
            }
        val storePath = Files.createTempDirectory("directory-canvas")
        try {
            val store = CanvasSessionStore(storePath)
            assertTrue(store.save(saved))
            val restored = store.load(saved.id)!!
            assertTrue(restored.directoryInitialized)
            assertEquals(saved.cards, restored.cards)
            val reopened = CanvasSessionPanel(project, opened, restored, services) {}
            try {
                PlatformTestUtil.waitWithEventsDispatching("The saved directory should open", { reopened.ready }, 30)
                assertEquals(saved.cards.map { it.id }, reopened.cardViews.keys.toList())
            } finally {
                Disposer.dispose(reopened)
            }
        } finally {
            storePath.toFile().deleteRecursively()
        }
    }

    fun testExternalDocumentationAttachesWithoutLanguageSupportAndRestoresItsSnapshot() {
        val sourceFile = myFixture.configureByText("Flow.java", source)
        val canvas = controller(sourceFile, CanvasSession.new("Flow.java"))
        runInCanvasBackground { canvas.loadRoot() }
        val method = canvas.open(CANVAS_ROOT, "entry")
        val path = Files.createTempFile("canvas-documentation-", ".md")
        try {
            Files.writeString(path, "# Documentation\nThis method starts the workflow.")
            val file =
                com.intellij.openapi.vfs.LocalFileSystem
                    .getInstance()
                    .refreshAndFindFileByNioFile(path)!!
            val attachment = runInCanvasBackground { canvas.attachFile(method.id, file) }
            assertEquals(CardKind.ATTACHMENT, attachment.kind)
            assertEquals(method.id, attachment.parentId)
            assertEquals(path.toString(), attachment.filePath)
            assertTrue(attachment.text.contains("This method starts the workflow."))
            assertEquals(file, canvas.source(attachment.id)!!.file)
            assertTrue(canvas.source(attachment.id)!!.links.isEmpty())
            val reopened = controller(sourceFile, canvas.model.session)
            runInCanvasBackground {
                reopened.loadRoot()
                reopened.restore()
            }
            assertEquals(attachment.text, reopened.source(attachment.id)!!.text)
            assertEquals(file, reopened.source(attachment.id)!!.file)
            assertTrue(canvasChainContext(reopened.model.session, method.id).contains("This method starts the workflow."))
        } finally {
            Files.deleteIfExists(path)
        }
    }

    fun testAttachmentCardsShowPictureAndTextPreviewsAndOpenOriginalTextInTheIde() {
        val file = myFixture.configureByText("Flow.java", source)
        val document = myFixture.addFileToProject("notes.md", "# Workflow documentation")
        val bitmap = java.awt.image.BufferedImage(80, 40, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val bytes =
            java.io
                .ByteArrayOutputStream()
                .also { javax.imageio.ImageIO.write(bitmap, "png", it) }
                .toByteArray()
        val image =
            java.util.Base64
                .getEncoder()
                .encodeToString(bytes)
        val model = CanvasSessionModel(CanvasSession.new("Flow.java"))
        val picture = model.attach(CANVAS_ROOT, "/missing/screenshot.png", "", CanvasAttachment("image/png", bytes.size.toLong(), image))
        val text =
            model.attach(
                CANVAS_ROOT,
                document.virtualFile.path,
                document.text,
                CanvasAttachment("text/markdown", document.textLength.toLong()),
            )
        val services =
            CanvasSessionServices(null, { error("Attachments should not request code summaries") }) { _, _ ->
                error("No chat requested")
            }
        val panel = CanvasSessionPanel(project, sessionFile(file, model.session), model.session, services) {}
        try {
            panel.setSize(1400, 900)
            PlatformTestUtil.waitWithEventsDispatching("Attachment previews should load", { panel.ready }, 30)

            fun descendants(container: Container): List<java.awt.Component> =
                container.components.flatMap {
                    listOf(it) + if (it is Container) descendants(it) else emptyList()
                }
            val pictureView = panel.cardViews.getValue(picture.id)
            assertEquals(1, descendants(pictureView).filterIsInstance<CanvasImagePreview>().size)
            assertEquals(
                document.text,
                panel.cardViews
                    .getValue(text.id)
                    .sourcePane!!
                    .source.text,
            )
            assertTrue(pictureView.menuActions().any { it.label == "Open file" })
            assertTrue(panel.cardViews.values.all { view -> view.menuActions().any { it.name == "canvas-attach-file" } })
            panel.navigate(panel.controller.source(text.id), text.filePath, 0)
            PlatformTestUtil.waitWithEventsDispatching(
                "Open file should open the original in the IDE",
                {
                    com.intellij.openapi.fileEditor.FileEditorManager
                        .getInstance(project)
                        .isFileOpen(document.virtualFile)
                },
                30,
            )
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testCardsOpenFromLinksAndSelectionsAndResolveAgainOnRestore() {
        val file = myFixture.configureByText("Flow.java", source)
        val canvas = controller(file, CanvasSession.new("Flow.java"))
        val root = runInCanvasBackground { canvas.loadRoot() }
        assertEquals(source, root.text)
        assertEquals(0, root.firstLine)

        val entry = canvas.open(CANVAS_ROOT, "entry")
        assertEquals(CardKind.SYMBOL, entry.kind)
        assertEquals("entry", entry.symbol!!.name.substringBefore('('))
        assertEquals(1, entry.anchor.line)
        assertEquals(1, entry.firstLine)
        assertTrue(entry.text, entry.text.contains("helper();"))
        assertEquals("Opening the same link again shows the open card", entry.id, canvas.open(CANVAS_ROOT, "entry").id)
        assertEquals(2, canvas.model.cards.size)

        val entrySource = canvas.source(entry.id)!!
        assertEquals(entry.text, entrySource.text)
        val helper = canvas.open(entry.id, "helper")
        assertEquals(entry.id, helper.parentId)
        assertTrue(helper.text.contains("int x = 1;"))
        assertEquals(listOf(CANVAS_ROOT, entry.id, helper.id), canvas.model.chain(helper.id).map { it.id })

        val start = entrySource.text.indexOf("helper();")
        val selection = canvas.openSelection(entry.id, start, start + "helper();".length)!!
        assertEquals(CardKind.SELECTION, selection.kind)
        assertEquals("helper();", selection.text)
        assertEquals(2, selection.anchor.line)
        assertEquals(2, selection.firstLine)
        assertTrue("The selection keeps the call's link", canvas.source(selection.id)!!.links.isNotEmpty())
        assertNull("Blank selections open nothing", canvas.openSelection(CANVAS_ROOT, 0, 0))

        // Reopening resolves each symbol again from a fresh graph.
        val restored = controller(file, canvas.model.session)
        runInCanvasBackground {
            restored.loadRoot()
            restored.restore()
        }
        for (card in listOf(entry, helper)) {
            val shown = restored.source(card.id)!!
            assertNull(shown.notice)
            assertEquals(card.symbol!!.name, restored.node(shown.node!!)!!.name)
            assertEquals(card.text, shown.text)
            assertTrue(shown.links.isNotEmpty() || card.id == helper.id)
        }
        assertNull(restored.source(selection.id)!!.notice)
        assertEquals(canvas.source(selection.id)!!.links, restored.source(selection.id)!!.links)

        // After a rename the helper is gone: it keeps its saved text, and its parent shows the changed code.
        WriteCommandAction.runWriteCommandAction(project) {
            val document = PsiDocumentManager.getInstance(project).getDocument(file)!!
            document.setText(source.replace("helper", "assist").replace("void entry() {", "void entry() {\n        int y = 2;"))
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
        val changed = controller(file, canvas.model.session)
        runInCanvasBackground {
            changed.loadRoot()
            changed.restore()
        }
        val entryNow = changed.source(entry.id)!!
        assertEquals(CANVAS_SOURCE_CHANGED, entryNow.notice)
        assertTrue(entryNow.text.contains("assist();"))
        assertTrue(
            "The saved snapshot follows the current code",
            changed.model
                .card(entry.id)!!
                .text
                .contains("assist();"),
        )
        val helperNow = changed.source(helper.id)!!
        assertEquals(CANVAS_SYMBOL_MISSING, helperNow.notice)
        assertEquals(helper.text, helperNow.text)
        assertTrue(helperNow.links.isEmpty())
        assertEquals(CANVAS_SELECTION_CHANGED, changed.source(selection.id)!!.notice)
        assertEquals("helper();", changed.model.card(selection.id)!!.text)
    }

    fun testExpandToFileKeepsChatAndBranchesAndRestoresFullFile() {
        val file = myFixture.configureByText("Flow.java", source)
        val canvas = controller(file, CanvasSession.new("Flow.java"))
        runInCanvasBackground { canvas.loadRoot() }
        val entry = canvas.open(CANVAS_ROOT, "entry")
        val helper = canvas.open(entry.id, "helper")
        val start = canvas.source(entry.id)!!.text.indexOf("helper();")
        val selection = canvas.openSelection(entry.id, start, start + "helper();".length)!!
        val messages = listOf(SavedMessage(ChatRole.USER, "Why?"), SavedMessage(ChatRole.ASSISTANT, "It delegates."))
        canvas.model.setMessages(entry.id, messages)
        canvas.model.setDraft(entry.id, "What else?")
        canvas.model.setSummary(entry.id, "Calls helper.")
        canvas.model.setFolded(entry.id, CardSection.SOURCE, true)
        runInCanvasBackground { canvas.expandToFile(entry.id) }

        val expanded = canvas.model.card(entry.id)!!
        assertTrue(expanded.wholeFile)
        assertEquals("Flow.java", expanded.title)
        assertEquals(source, canvas.source(entry.id)!!.text)
        assertEquals(0, expanded.firstLine)
        assertEquals(messages, expanded.messages)
        assertEquals("What else?", expanded.draft)
        assertNull(expanded.summary)
        assertFalse(CardSection.SOURCE in expanded.folded)
        assertEquals("The original link still finds this card", entry.id, canvas.open(CANVAS_ROOT, "entry").id)
        assertEquals(
            "The child moves to the same call in the full file",
            source.indexOf("helper();"),
            canvas.model
                .card(helper.id)!!
                .anchor.startOffset,
        )
        assertEquals("The same call still finds its existing child", helper.id, canvas.open(entry.id, "helper").id)
        val another = canvas.open(entry.id, "Flow")
        assertEquals(entry.id, another.parentId)
        assertTrue(canvasChainContext(canvas.model.session, entry.id).contains("Current card [card ${entry.id}]: file Flow.java"))

        val restored = controller(file, canvas.model.session)
        runInCanvasBackground {
            restored.loadRoot()
            restored.restore()
        }
        assertEquals(source, restored.source(entry.id)!!.text)
        assertTrue(restored.model.card(entry.id)!!.wholeFile)
        assertEquals(messages, restored.model.card(entry.id)!!.messages)
        assertNull(restored.source(selection.id)!!.notice)
        assertTrue(restored.source(selection.id)!!.links.isNotEmpty())
    }

    fun testRefreshAfterAnEditReadsTheCodeAgainAndKeepsCardsAndChats() {
        val file = myFixture.configureByText("Flow.java", source)
        val canvas = controller(file, CanvasSession.new("Flow.java"))
        runInCanvasBackground { canvas.loadRoot() }
        val entry = canvas.open(CANVAS_ROOT, "entry")
        val messages = listOf(SavedMessage(ChatRole.USER, "Why?"), SavedMessage(ChatRole.ASSISTANT, "It delegates."))
        canvas.model.setMessages(entry.id, messages)
        val (link, target) = canvas.link(canvas.source(entry.id)!!, "helper")

        WriteCommandAction.runWriteCommandAction(project) {
            val document = PsiDocumentManager.getInstance(project).getDocument(file)!!
            document.setText(source.replace("void entry() {", "void entry() {\n        int y = 2;"))
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
        val stale = runCatching { runInCanvasBackground { canvas.openSymbol(entry.id, link.range.first, link.range.last + 1, target) } }
        assertTrue(
            "An edit stops the stale graph",
            stale
                .exceptionOrNull()
                ?.message
                .orEmpty()
                .startsWith("Source changed"),
        )

        val root = runInCanvasBackground { canvas.refresh() }
        assertTrue(root.text.contains("int y = 2;"))
        assertSame(root, canvas.source(CANVAS_ROOT))
        val entryNow = canvas.source(entry.id)!!
        assertEquals(CANVAS_SOURCE_CHANGED, entryNow.notice)
        assertTrue(entryNow.text.contains("int y = 2;"))
        assertEquals(
            entry.id,
            canvas.model.cards
                .drop(1)
                .single()
                .id,
        )
        assertEquals(messages, canvas.model.card(entry.id)!!.messages)
        assertTrue(
            "The snapshot follows the current code",
            canvas.model
                .card(entry.id)!!
                .text
                .contains("int y = 2;"),
        )
        val helper = canvas.open(entry.id, "helper")
        assertEquals(entry.id, helper.parentId)
        assertTrue(helper.text.contains("int x = 1;"))
    }

    fun testPanelRefreshKeepsViewsAndChatsAndDropsTheDiffOfAnEditedFile() {
        val file = myFixture.configureByText("Flow.java", source)
        val services =
            CanvasSessionServices(
                null,
                { { Completion("Summary.", finishReason = FinishReason.COMPLETE) } },
                summaryTools = { emptyList() },
            ) { _, _ -> error("No chat requested") }
        val session = CanvasSession.new("Flow.java")
        val plain = sessionFile(file, session)
        val patch = "@@ -6,1 +6,1 @@\n-        int x = 0;\n+        int x = 1;\n"
        val opened =
            CanvasSessionFile(
                plain.source,
                plain.rootPath,
                plain.exploration,
                plain.root,
                session,
                mapOf(file.virtualFile.path to patch),
            )
        val panel = CanvasSessionPanel(project, opened, session, services) {}
        try {
            panel.setSize(1400, 900)
            PlatformTestUtil.waitWithEventsDispatching("The root file should be shown", { panel.ready }, 30)
            val (link, target) = panel.controller.link(panel.controller.source(CANVAS_ROOT)!!, "entry")
            val job = panel.openSymbol(CANVAS_ROOT, link, target)
            PlatformTestUtil.waitWithEventsDispatching("The card should open", { job.isCompleted }, 30)
            val card =
                panel.model.cards
                    .drop(1)
                    .single()
            val messages = listOf(SavedMessage(ChatRole.USER, "Why?"), SavedMessage(ChatRole.ASSISTANT, "It delegates."))
            panel.model.setMessages(card.id, messages)
            val view = panel.cardViews.getValue(card.id)
            val rootSource =
                (panel.canvas.components.single { it.name == "canvas-root" } as Container)
                    .components
                    .filterIsInstance<CanvasSourceSection>()
                    .single()
            assertTrue(rootSource.diffTab.isVisible)

            WriteCommandAction.runWriteCommandAction(project) {
                val document = PsiDocumentManager.getInstance(project).getDocument(file)!!
                document.setText(source.replace("void entry() {", "void entry() {\n        int y = 2;"))
                PsiDocumentManager.getInstance(project).commitDocument(document)
            }
            val refresh = panel.refresh()!!
            assertFalse("Nothing opens while refreshing", panel.ready)
            PlatformTestUtil.waitWithEventsDispatching("The canvas should refresh", { refresh.isCompleted && panel.ready }, 30)

            assertSame("The card view and its chat stay", view, panel.cardViews.getValue(card.id))
            assertEquals(messages, view.card.messages)
            assertTrue(
                view.sourcePane!!
                    .source.text
                    .contains("int y = 2;"),
            )
            val rootPane = panel.rootSourcePane!!
            assertTrue(rootPane.source.text.contains("int y = 2;"))
            assertFalse("The patch no longer numbers the edited file", rootSource.diffTab.isVisible)

            val (helperLink, helper) = panel.controller.link(panel.controller.source(card.id)!!, "helper")
            val next = panel.openSymbol(card.id, helperLink, helper)
            PlatformTestUtil.waitWithEventsDispatching("A card should open from the refreshed code", { next.isCompleted }, 30)
            assertEquals(3, panel.model.cards.size)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testExpandCrossFileSymbolDiscoversLinksOutsideItsOriginalScope() {
        val other =
            myFixture.addFileToProject(
                "Other.java",
                """
                class Other {
                    static void target() {}
                    static void sibling() { target(); }
                }
                """.trimIndent(),
            )
        val file = myFixture.configureByText("Flow.java", "class Flow { void entry() { Other.target(); } }")
        val canvas = controller(file, CanvasSession.new("Flow.java"))
        runInCanvasBackground { canvas.loadRoot() }
        val target = canvas.open(CANVAS_ROOT, "target")
        assertFalse(canvas.source(target.id)!!.text.contains("sibling"))
        runInCanvasBackground { canvas.expandToFile(target.id) }
        assertEquals(other.text, canvas.source(target.id)!!.text)
        val sibling = canvas.open(target.id, "sibling")
        assertEquals(target.id, sibling.parentId)
        assertTrue(sibling.text.contains("target();"))

        val restored = controller(file, canvas.model.session)
        runInCanvasBackground {
            restored.loadRoot()
            restored.restore()
        }
        assertEquals(other.text, restored.source(target.id)!!.text)
        assertNotNull(restored.source(sibling.id)!!.node)
    }

    fun testDeclarationsAndFilesOutsideTheChainOpenAsCardsAndResolveAgainOnRestore() {
        val other = myFixture.addFileToProject("Other.java", "class Other {\n    static void target() {}\n    static void unused() {}\n}")
        val file = myFixture.configureByText("Flow.java", source)
        val canvas = controller(file, CanvasSession.new("Flow.java"))
        runInCanvasBackground { canvas.loadRoot() }
        val entry = canvas.open(CANVAS_ROOT, "entry")
        assertFalse(
            "Nothing on the canvas links to it yet",
            canvas
                .source(entry.id)!!
                .links
                .flatMap { it.targets }
                .any { canvas.node(it)?.name?.startsWith("unused") == true },
        )

        val declared = runInCanvasBackground { canvas.declarations(other.virtualFile, "unused") }
        assertEquals(1, declared.size)
        assertEquals(3, canvas.target(declared.single().id)!!.line)
        val unused = runInCanvasBackground { canvas.openSymbol(entry.id, 4, 8, declared.single().id) }
        assertEquals(entry.id, unused.parentId)
        assertTrue(unused.text, unused.text.contains("static void unused()"))
        assertTrue(unused.filePath.endsWith("Other.java"))

        val whole = runInCanvasBackground { canvas.openFile(entry.id, 4, 8, other.virtualFile) }
        assertTrue(whole.wholeFile)
        assertEquals(entry.id, whole.parentId)
        assertEquals(other.text, canvas.source(whole.id)!!.text)
        assertTrue("The file's symbols are clickable", canvas.source(whole.id)!!.links.isNotEmpty())
        assertEquals(whole.id, runInCanvasBackground { canvas.openFile(entry.id, 4, 8, other.virtualFile) }.id)

        val restored = controller(file, canvas.model.session)
        runInCanvasBackground {
            restored.loadRoot()
            restored.restore()
        }
        assertNull(restored.source(unused.id)!!.notice)
        assertEquals("unused", restored.node(restored.source(unused.id)!!.node!!)!!.name.substringBefore('('))
        assertEquals(other.text, restored.source(whole.id)!!.text)
        assertTrue(restored.model.card(whole.id)!!.wholeFile)
    }

    fun testSelectionCanExpandToFileWithItsChildStillAnchored() {
        val file = myFixture.configureByText("Flow.java", source)
        val canvas = controller(file, CanvasSession.new("Flow.java"))
        runInCanvasBackground { canvas.loadRoot() }
        val start = source.indexOf("helper();")
        val selection = canvas.openSelection(CANVAS_ROOT, start, start + "helper();".length)!!
        val child = canvas.open(selection.id, "helper")
        runInCanvasBackground { canvas.expandToFile(selection.id) }
        assertEquals(source, canvas.source(selection.id)!!.text)
        assertEquals(
            start,
            canvas.model
                .card(child.id)!!
                .anchor.startOffset,
        )
        assertEquals(child.id, canvas.open(selection.id, "helper").id)
    }

    fun testFullFileBeyondSnapshotLimitRemainsVisibleAndLinked() {
        val large =
            "class Flow {\n    void entry() {}\n" + "    // More file context.\n".repeat(2000) +
                "    void last() {}\n}"
        val file = myFixture.configureByText("Flow.java", large)
        val canvas = controller(file, CanvasSession.new("Flow.java"))
        runInCanvasBackground { canvas.loadRoot() }
        val entry = canvas.open(CANVAS_ROOT, "entry")
        runInCanvasBackground { canvas.expandToFile(entry.id) }
        val expanded = canvas.model.card(entry.id)!!
        assertTrue(expanded.textTruncated)
        assertTrue(expanded.text.length <= CANVAS_CARD_TEXT_LIMIT)
        assertEquals(large, canvas.source(entry.id)!!.text)
        val last = canvas.open(entry.id, "last")
        assertTrue(canvas.source(last.id)!!.text.contains("void last()"))
        assertTrue(canvasChainContext(canvas.model.session, entry.id).contains("use read_file"))
    }

    fun testRestoredChildHangsBesideItsLineInALongCard() {
        val file = myFixture.configureByText("Flow.java", source)
        val long = (1..400).joinToString("") { "line $it of the file\n" }
        val anchor = long.indexOf("line 300 ")
        val parent = CanvasCard("long", CANVAS_ROOT, CardKind.SELECTION, CardAnchor(0, 5, 0), null, "Flow.java", 0, long)
        val child = CanvasCard("child", "long", CardKind.SELECTION, CardAnchor(anchor, anchor + 4, 299), null, "Flow.java", 0, "child\n")
        val session = CanvasSession.new("Flow.java").let { it.copy(cards = it.cards + parent + child) }
        val services =
            CanvasSessionServices(
                null,
                { error("No summary requested") },
                summaryTools = { emptyList() },
            ) { _, _ -> error("No chat requested") }
        val panel = CanvasSessionPanel(project, sessionFile(file, session), session, services) {}
        try {
            panel.setSize(1400, 900)
            PlatformTestUtil.waitWithEventsDispatching("The session should load", { panel.ready }, 30)
            // All events, not just invocations: the scroll to the child line follows queued component resize events.
            repeat(3) {
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                relayout(panel.canvas)
            }
            val long = panel.cardViews.getValue("long")
            val shown = panel.cardViews.getValue("child")
            val editor = long.sourcePane!!.editor
            assertTrue(
                "The long card's code reopens scrolled to the child's line",
                editor.scrollingModel.visibleArea.contains(0, editor.offsetToXY(anchor).y),
            )
            assertTrue(
                "The child sits beside its parent, not far below it (${shown.y} vs ${long.y}+${long.height})",
                shown.y < long.y + long.height,
            )
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testRestoresSmallZoomAndCanZoomBackIn() {
        val file = myFixture.configureByText("Flow.java", source)
        val card =
            CanvasCard(
                "selection",
                CANVAS_ROOT,
                CardKind.SELECTION,
                CardAnchor(0, source.length, 0),
                null,
                "Flow.java",
                0,
                source,
                summary = "A saved summary with wrapping text. ".repeat(50),
                chats =
                    listOf(
                        CanvasChat(
                            messages =
                                listOf(
                                    SavedMessage(
                                        ChatRole.ASSISTANT,
                                        "A saved answer with wrapping text. ".repeat(50),
                                    ),
                                ),
                        ),
                    ),
            )
        val session = CanvasSession.new("Flow.java").let { it.copy(view = CanvasView(0.05, 300, 200), cards = it.cards + card) }
        val services =
            CanvasSessionServices(
                null,
                { error("No summary requested") },
                summaryTools = { emptyList() },
            ) { _, _ -> error("No chat requested") }
        val panel = CanvasSessionPanel(project, sessionFile(file, session), session, services) {}
        try {
            panel.setSize(1400, 900)
            PlatformTestUtil.waitWithEventsDispatching("The zoomed file should load", { panel.ready }, 30)
            assertEquals(0.05, panel.zoom, 0.001)
            val viewport = panel.canvas.parent as javax.swing.JViewport
            PlatformTestUtil.waitWithEventsDispatching(
                "The saved scroll position should be restored",
                { viewport.viewPosition == java.awt.Point(300, 200) },
                30,
            )
            assertEquals(
                card.summary,
                panel.model.cards
                    .drop(1)
                    .single()
                    .summary,
            )
            assertEquals(
                card.messages,
                panel.model.cards
                    .drop(1)
                    .single()
                    .messages,
            )
            panel.zoomTo(1.0)
            assertEquals(1.0, panel.zoom, 0.001)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testChatOpeningToolsMarkNewCardsAndKeepOriginalOpenerWhenRevealing() {
        val other = myFixture.addFileToProject("Other.java", "class Other { static void unused() {} }")
        val file = myFixture.configureByText("Flow.java", source)
        val session = CanvasSession.new("Flow.java")
        val services =
            CanvasSessionServices(
                null,
                { { Completion("Summary", finishReason = FinishReason.COMPLETE) } },
                summaryTools = { emptyList() },
            ) { _, _ ->
                object : ChatBackend {
                    override suspend fun reply(
                        messages: List<ChatMessage>,
                        onToolCall: suspend (ToolCallEvent) -> Unit,
                    ) = "Answer"
                }
            }
        val panel = CanvasSessionPanel(project, sessionFile(file, session), session, services) {}
        try {
            panel.setSize(1400, 900)
            PlatformTestUtil.waitWithEventsDispatching("The root file should be shown", { panel.ready }, 30)
            val root = panel.controller.source(CANVAS_ROOT)!!
            val (_, target) = panel.controller.link(root, "entry")
            val link =
                root.links
                    .filter { target in it.targets }
                    .minWith(compareBy({ it.range.first }, { it.range.last - it.range.first }))
            val job = panel.openSymbol(CANVAS_ROOT, link, target)
            PlatformTestUtil.waitWithEventsDispatching("The reader's card should open", { job.isCompleted }, 30)
            val entry =
                panel.model.cards
                    .drop(1)
                    .single()
            assertEquals(CardOpenedBy.USER, entry.openedBy)
            val tools = canvasTools(panel.actions, entry.id, maxOpened = 10)

            fun call(
                name: String,
                arguments: JsonObject = JsonObject(),
            ) = runInCanvasBackground {
                tools.first { it.definition.name == name }.call(arguments)
            }

            fun args(vararg values: Pair<String, String>) =
                JsonObject().apply {
                    values.forEach { (key, value) -> addProperty(key, value) }
                }

            fun badge(cardId: String): JLabel {
                fun labels(container: Container): List<JLabel> =
                    container.components.flatMap {
                        (if (it is JLabel) listOf(it) else emptyList()) + (if (it is Container) labels(it) else emptyList())
                    }
                return labels(panel.cardViews.getValue(cardId)).single { it.name == "canvas-opened-by-llm" }
            }

            call("open_symbol", args("name" to "helper"))
            val helper = panel.model.cards.last()
            assertEquals(CardOpenedBy.LLM, helper.openedBy)
            assertTrue(badge(helper.id).isVisible)
            assertEquals("LLM", badge(helper.id).text)
            assertEquals("Opened by the LLM through chat tools", badge(helper.id).toolTipText)
            panel.model.setFolded(helper.id, CardSection.META, true)
            assertTrue("The marker stays visible with folded metadata", badge(helper.id).isVisible)

            call("open_symbol", args("card" to "root", "name" to "entry"))
            call("show_card", args("card" to entry.id))
            assertEquals("Revealing existing cards opens no new cards", 3, panel.model.cards.size)
            assertEquals(CardOpenedBy.USER, panel.model.card(entry.id)!!.openedBy)
            assertFalse(badge(entry.id).isVisible)
            val helperAgain =
                runInCanvasBackground {
                    panel.controller.openSymbol(
                        entry.id,
                        helper.anchor.startOffset,
                        helper.anchor.endOffset,
                        panel.controller.source(helper.id)!!.node!!,
                    )
                }
            assertEquals(helper.id, helperAgain.id)
            assertEquals(CardOpenedBy.LLM, panel.model.card(helper.id)!!.openedBy)

            call("open_selection", JsonObject().apply { addProperty("start_line", 3) })
            val selection = panel.model.cards.last()
            assertEquals(CardKind.SELECTION, selection.kind)
            assertEquals(CardOpenedBy.LLM, selection.openedBy)
            assertTrue(badge(selection.id).isVisible)

            val path = panel.controller.relative(other.virtualFile.path)!!
            call("open_declaration", args("path" to path, "name" to "unused"))
            assertEquals(
                CardOpenedBy.LLM,
                panel.model.cards
                    .last()
                    .openedBy,
            )
            call("open_file", args("path" to path))
            val whole = panel.model.cards.last()
            assertTrue(whole.wholeFile)
            assertEquals(CardOpenedBy.LLM, whole.openedBy)
            assertTrue(badge(whole.id).isVisible)

            runInCanvasBackground { panel.controller.expandToFile(helper.id) }
            assertTrue(badge(helper.id).isVisible)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testRootSectionsMatchCardOrderAndSummaryRunsOnlyOnClick() {
        val file = myFixture.configureByText("Flow.java", source)
        val storeDir = Files.createTempDirectory("canvas-root-summary")
        Disposer.register(testRootDisposable) { storeDir.toFile().deleteRecursively() }
        val store = CanvasSessionStore(storeDir)
        val calls =
            java.util.concurrent.atomic
                .AtomicInteger()
        val services =
            CanvasSessionServices(store, {
                {
                    calls.incrementAndGet()
                    Completion("The Flow file.", finishReason = FinishReason.COMPLETE)
                }
            }, summaryTools = { emptyList() }) { _, _ -> error("No chat requested") }
        var panel: CanvasSessionPanel? = null
        try {
            fun open(session: CanvasSession): CanvasSessionPanel {
                val opened = CanvasSessionPanel(project, sessionFile(file, session), session, services) {}
                panel = opened
                opened.setSize(1400, 900)
                PlatformTestUtil.waitWithEventsDispatching("The file should load", { opened.ready }, 30)
                return opened
            }

            fun sections(opened: CanvasSessionPanel): List<CanvasFoldSection> =
                (opened.canvas.components.single { it.name == "canvas-root" } as Container)
                    .components
                    .filterIsInstance<CanvasFoldSection>()
                    .filter { it.section != CardSection.USAGES }
            val opened = open(CanvasSession.new("Flow.java"))
            assertEquals(0, calls.get())
            assertEquals(
                listOf(CardSection.SUMMARY, CardSection.SOURCE, CardSection.CHAT),
                sections(opened).map { it.section },
            )
            for (section in sections(opened)) {
                opened.model.toggleFolded(CANVAS_ROOT, section.section)
                assertFalse(section.body.isVisible)
                opened.model.toggleFolded(CANVAS_ROOT, section.section)
                assertTrue(section.body.isVisible)
            }
            assertEquals(0, calls.get())
            val summarySection = sections(opened).first()

            fun links(container: Container): List<com.intellij.ui.components.ActionLink> =
                container.components.flatMap {
                    (if (it is com.intellij.ui.components.ActionLink) listOf(it) else emptyList()) +
                        (if (it is Container) links(it) else emptyList())
                }
            links(summarySection).single { it.text == "Summarize" }.doClick()
            PlatformTestUtil.waitWithEventsDispatching(
                "The requested summary should arrive",
                { opened.model.session.root.summary != null },
                30,
            )
            assertEquals(1, calls.get())
            assertEquals("The Flow file.", opened.model.session.root.summary)
            opened.model.setFolded(CANVAS_ROOT, CardSection.SOURCE, true)
            opened.model.setFolded(CANVAS_ROOT, CardSection.CHAT, true)
            val saved = opened.model.session
            assertTrue(store.save(saved))
            Disposer.dispose(opened)
            PlatformTestUtil.waitWithEventsDispatching(
                "Autosave flush should complete",
                { opened.lastFlushJob?.isCompleted != false },
                10,
            )
            panel = null
            val restored = open(store.load(saved.id)!!)
            assertEquals(saved.root, restored.model.session.root)
            assertFalse(sections(restored).single { it.section == CardSection.SOURCE }.body.isVisible)
            assertFalse(sections(restored).single { it.section == CardSection.CHAT }.body.isVisible)
            assertEquals(1, calls.get())
        } finally {
            panel?.let(Disposer::dispose)
        }
    }

    fun testDiffSourceShowsOnlyForFilesFromADiffAndOnlyHunksWithinACard() {
        val file = myFixture.configureByText("Flow.java", source)
        val services =
            CanvasSessionServices(
                null,
                { { Completion("Summary.", finishReason = FinishReason.COMPLETE) } },
                summaryTools = { emptyList() },
            ) { _, _ -> error("No chat requested") }
        val session = CanvasSession.new("Flow.java")
        val plain = sessionFile(file, session)
        val patch = "@@ -6,1 +6,1 @@\n-        int x = 0;\n+        int x = 1;\n"
        val opened =
            CanvasSessionFile(
                plain.source,
                plain.rootPath,
                plain.exploration,
                plain.root,
                session,
                mapOf(file.virtualFile.path to patch),
            )
        val panel = CanvasSessionPanel(project, opened, session, services) {}
        try {
            panel.setSize(1400, 900)
            PlatformTestUtil.waitWithEventsDispatching("The root file should be shown", { panel.ready }, 30)
            val rootSections =
                (panel.canvas.components.single { it.name == "canvas-root" } as Container)
                    .components
                    .filterIsInstance<CanvasFoldSection>()
                    .filter { it.section != CardSection.USAGES }
            assertEquals(
                listOf(CardSection.SUMMARY, CardSection.SOURCE, CardSection.CHAT),
                rootSections.map { it.section },
            )
            val tabs = rootSections.single { it.section == CardSection.SOURCE } as CanvasSourceSection
            val body = tabs.body as Container

            fun click(label: JLabel) =
                label.mouseListeners.forEach {
                    it.mouseClicked(
                        MouseEvent(label, MouseEvent.MOUSE_CLICKED, 0, InputEvent.BUTTON1_DOWN_MASK, 1, 1, 1, false, MouseEvent.BUTTON1),
                    )
                }
            assertEquals("Diff · +1 −1", tabs.diffTab.text)
            assertTrue(tabs.diffTab.isVisible)
            assertFalse("The source shows first", tabs.showsDiff)
            assertSame(panel.rootSourcePane, (body.components.single() as Container).components.single())
            click(tabs.diffTab)
            assertTrue("One tab shows at a time", body.components.single() is CanvasDiffPane)
            click(tabs.diffTab)
            assertFalse("The shown tab folds the section", body.isVisible)
            click(tabs.title)
            assertTrue("The other tab shows, unfolded", body.isVisible && body.components.single() !is CanvasDiffPane)

            fun open(name: String): CanvasCardView {
                val (link, target) = panel.controller.link(panel.controller.source(CANVAS_ROOT)!!, name)
                val job = panel.openSymbol(CANVAS_ROOT, link, target)
                PlatformTestUtil.waitWithEventsDispatching("The card should open", { job.isCompleted }, 30)
                return panel.cardViews.getValue(
                    panel.model.cards
                        .last()
                        .id,
                )
            }
            val entry = open("entry")
            val entryTabs = entry.components.filterIsInstance<CanvasSourceSection>().single()
            assertNull("entry has no changed lines", entry.diffPane)
            assertFalse(entryTabs.hasDiff)
            val helper = open("helper")
            val helperTabs = helper.components.filterIsInstance<CanvasSourceSection>().single()
            assertTrue("helper offers a Diff tab", helperTabs.hasDiff)
            assertNull("Diff viewer is created lazily on first click", helper.diffPane)
            click(helperTabs.diffTab)
            assertEquals(listOf("        int x = 0;", "        int x = 1;"), helper.diffPane!!.rows.map { it.text })
            click(helperTabs.title)
            assertNull("Switching back to Source disposes the diff viewer", helper.diffPane)
            panel.expandToFile(entry.id)
            PlatformTestUtil.waitWithEventsDispatching("The card should show the whole file", { entryTabs.hasDiff }, 30)
            assertNull("Expanded card diff viewer stays lazy until opened", entry.diffPane)
            click(entryTabs.diffTab)
            assertEquals(2, entry.diffPane!!.rows.size)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testTheRootFileChatsLikeACardBeforeAnyCardIsOpen() {
        val file = myFixture.configureByText("Flow.java", source)
        val directory = Files.createTempDirectory("canvas-sessions")
        Disposer.register(testRootDisposable) { directory.toFile().deleteRecursively() }
        val store = CanvasSessionStore(directory)
        val asked = java.util.Collections.synchronizedList(mutableListOf<Pair<String?, String>>())
        val services =
            CanvasSessionServices(
                store,
                { { Completion("Summary", finishReason = FinishReason.COMPLETE) } },
                summaryTools = { emptyList() },
            ) { _, cardId ->
                object : ChatBackend {
                    override suspend fun reply(
                        messages: List<ChatMessage>,
                        onToolCall: suspend (ToolCallEvent) -> Unit,
                    ): String {
                        asked += cardId to messages.last().text
                        return "It is the Flow class."
                    }
                }
            }
        val session = CanvasSession.new("Flow.java")
        val panel = CanvasSessionPanel(project, sessionFile(file, session), session, services) {}
        try {
            panel.setSize(1400, 900)
            PlatformTestUtil.waitWithEventsDispatching("The root file should be shown", { panel.ready }, 30)
            val chat = panel.rootChat!!
            assertEquals(1, panel.model.cards.size)
            chat.send("What does this file do?")
            PlatformTestUtil.waitWithEventsDispatching(
                "The root chat should answer",
                {
                    panel.model.session.root.messages
                        .any { it.role == ChatRole.ASSISTANT }
                },
                30,
            )
            assertEquals(listOf<Pair<String?, String>>(CANVAS_ROOT to "What does this file do?"), asked.toList())
            assertEquals(
                listOf(ChatRole.NOTICE, ChatRole.USER, ChatRole.ASSISTANT),
                panel.model.session.root.messages
                    .map { it.role },
            )
            assertEquals(
                "Ask about the file Flow.java.",
                panel.model.session.root.messages
                    .first()
                    .text
                    .substringBefore(" I read"),
            )

            val first = panel.model.session.root.activeChatId
            chat.input.text = "Root draft"
            val second = panel.model.addChat(CANVAS_ROOT)!!
            assertEquals("", chat.input.text)
            panel.model.selectChat(CANVAS_ROOT, first)
            assertEquals("Root draft", chat.input.text)
            assertEquals(
                listOf(first, second.id),
                panel.model.session.root.chats
                    .map { it.id },
            )

            val tools = canvasTools(panel.actions, CANVAS_ROOT, maxOpened = 10)
            runInCanvasBackground {
                tools.first { it.definition.name == "open_symbol" }.call(
                    JsonObject().apply { addProperty("name", "entry") },
                )
            }
            val opened =
                panel.model.cards
                    .drop(1)
                    .single()
            assertEquals(CANVAS_ROOT, opened.parentId)
            assertEquals(CardOpenedBy.LLM, opened.openedBy)
            panel.model.toggleFolded(CANVAS_ROOT, CardSection.CHAT)
            panel.canvas.doLayout()
            assertTrue("The card still sits right of the root file", panel.cardViews.getValue(opened.id).x > 0)
            assertTrue(store.save(panel.model.session))
            assertEquals(panel.model.session.root, store.load(session.id)!!.root)
        } finally {
            Disposer.dispose(panel)
            PlatformTestUtil.waitWithEventsDispatching(
                "Autosave flush should complete",
                { panel.lastFlushJob?.isCompleted != false },
                10,
            )
        }
    }

    fun testCardSummaryRunsOnRequestAndPanelSavesOnDispose() {
        val file = myFixture.configureByText("Flow.java", source)
        val directory = Files.createTempDirectory("canvas-sessions")
        Disposer.register(testRootDisposable) { directory.toFile().deleteRecursively() }
        val store = CanvasSessionStore(directory)
        val summaryCalls =
            java.util.concurrent.atomic
                .AtomicInteger()
        val services =
            CanvasSessionServices(store, {
                {
                    summaryCalls.incrementAndGet()
                    Completion("Calls the helper.", finishReason = FinishReason.COMPLETE)
                }
            }, summaryTools = { emptyList() }) { _, _ -> error("No chat requested") }
        val session = CanvasSession.new("Flow.java")
        var switched: CanvasSession? = null
        val panel = CanvasSessionPanel(project, sessionFile(file, session), session, services) { switched = it }
        try {
            panel.setSize(1400, 900)
            PlatformTestUtil.waitWithEventsDispatching("The root file should be shown", { panel.ready }, 30)
            val (link, target) = panel.controller.link(panel.controller.source(CANVAS_ROOT)!!, "entry")
            val job = panel.openSymbol(CANVAS_ROOT, link, target)
            PlatformTestUtil.waitWithEventsDispatching("The card should open", { job.isCompleted }, 30)
            val card =
                panel.model.cards
                    .drop(1)
                    .single()
            val view = panel.cardViews.getValue(card.id)
            assertNotNull(view.sourcePane)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals("Opening a card does not request a summary", 0, summaryCalls.get())
            assertNull("Opening a card does not summarize it", panel.model.card(card.id)!!.summary)

            view.requestSummary()
            assertEquals("Summarizing…", view.summaryStatus.text)
            assertTrue(view.summaryStatus.isVisible)
            PlatformTestUtil.waitWithEventsDispatching(
                "The requested summary should arrive",
                { panel.model.card(card.id)!!.summary != null },
                30,
            )
            assertEquals("Calls the helper.", panel.model.card(card.id)!!.summary)
            assertFalse("The summary status should clear when the result arrives", view.summaryStatus.isVisible)

            view.requestSummary()
            assertTrue("Regenerating should show progress even with an existing summary", view.summaryStatus.isVisible)
            PlatformTestUtil.waitWithEventsDispatching(
                "Recreating the same summary should clear the status",
                { !view.summaryStatus.isVisible },
                30,
            )

            panel.model.toggleFolded(card.id, CardSection.SOURCE)
            assertFalse("Folding hides the source", view.sourcePane!!.isVisible)
            relayout(panel)
            assertTrue("The card sits right of the root file", view.x > 0 && view.width > 0)

            val start =
                panel.controller
                    .source(CANVAS_ROOT)!!
                    .text
                    .indexOf("void helper")
            panel.controller.openSelection(CANVAS_ROOT, start, start + 11)
            assertEquals(3, panel.cardViews.size)
            panel.close(card.id)
            assertEquals(2, panel.cardViews.size)
        } finally {
            Disposer.dispose(panel)
            PlatformTestUtil.waitWithEventsDispatching(
                "Autosave flush should complete",
                { panel.lastFlushJob?.isCompleted != false },
                10,
            )
        }
        assertNull(switched)
        val saved = store.load(session.id)!!
        assertEquals(2, saved.cards.size)
        assertEquals(CardKind.SELECTION, saved.cards.last().kind)
        assertEquals("void helper", saved.cards.last().text)
    }

    fun testCardChatSurvivesExpandToFileAndSupportsConcurrentTabs() {
        val file = myFixture.configureByText("Flow.java", source)
        val directory = Files.createTempDirectory("canvas-sessions")
        Disposer.register(testRootDisposable) { directory.toFile().deleteRecursively() }
        val store = CanvasSessionStore(directory)
        val asked = java.util.Collections.synchronizedList(mutableListOf<List<ChatMessage>>())
        val slowReply = CompletableDeferred<Unit>()
        val closedReply = CompletableDeferred<Unit>()
        val services =
            CanvasSessionServices(
                store,
                { { Completion("Calls the helper.", finishReason = FinishReason.COMPLETE) } },
                summaryTools = { emptyList() },
            ) { _, _ ->
                object : ChatBackend {
                    override suspend fun reply(
                        messages: List<ChatMessage>,
                        onToolCall: suspend (ToolCallEvent) -> Unit,
                    ): String {
                        asked += messages
                        if (messages.last().text == "Slow question") slowReply.await()
                        if (messages.last().text.startsWith("Close question")) {
                            try {
                                awaitCancellation()
                            } finally {
                                closedReply.complete(Unit)
                            }
                        }
                        return "It calls helper."
                    }
                }
            }
        val session = CanvasSession.new("Flow.java")
        val panel = CanvasSessionPanel(project, sessionFile(file, session), session, services) {}
        try {
            panel.setSize(1400, 900)
            PlatformTestUtil.waitWithEventsDispatching("The root file should be shown", { panel.ready }, 30)
            val (link, target) = panel.controller.link(panel.controller.source(CANVAS_ROOT)!!, "entry")
            val job = panel.openSymbol(CANVAS_ROOT, link, target)
            PlatformTestUtil.waitWithEventsDispatching("The card should open", { job.isCompleted }, 30)
            val card =
                panel.model.cards
                    .drop(1)
                    .single()
            val view = panel.cardViews.getValue(card.id)

            view.send("What does entry do?")
            PlatformTestUtil.waitWithEventsDispatching(
                "The chat should answer",
                {
                    panel.model
                        .card(card.id)!!
                        .messages
                        .any { it.role == ChatRole.ASSISTANT }
                },
                30,
            )
            assertEquals("What does entry do?", asked.single().last().text)
            assertEquals(
                listOf(ChatRole.NOTICE, ChatRole.USER, ChatRole.ASSISTANT),
                panel.model
                    .card(card.id)!!
                    .messages
                    .map { it.role },
            )

            val oldPane = view.sourcePane
            panel.expandToFile(card.id)
            PlatformTestUtil.waitWithEventsDispatching("The card should show the whole file", { panel.model.card(card.id)!!.wholeFile }, 30)
            assertEquals(source, view.sourcePane!!.source.text)
            assertNotSame(oldPane, view.sourcePane)
            view.send("What else is in this file?")
            PlatformTestUtil.waitWithEventsDispatching(
                "The existing chat should answer again",
                {
                    panel.model
                        .card(card.id)!!
                        .messages
                        .count { it.role == ChatRole.ASSISTANT } == 2
                },
                30,
            )
            assertEquals(2, asked.last().count { it.role == ChatRole.USER })

            val firstChat = panel.model.card(card.id)!!.activeChatId
            view.input.text = "First draft"
            view.send("Slow question")
            PlatformTestUtil.waitWithEventsDispatching(
                "The first tab should start its reply",
                { asked.any { it.last().text == "Slow question" } },
                30,
            )
            val secondChat = panel.model.addChat(card.id)!!
            assertEquals("", view.input.text)
            view.input.text = "Second draft"
            view.send("Independent question")
            PlatformTestUtil.waitWithEventsDispatching(
                "The second tab should answer while the first is busy",
                {
                    panel.model
                        .card(card.id)!!
                        .messages
                        .any { it.role == ChatRole.ASSISTANT }
                },
                30,
            )
            assertEquals(listOf("Independent question"), asked.last().filter { it.role != ChatRole.NOTICE }.map { it.text })
            slowReply.complete(Unit)
            PlatformTestUtil.waitWithEventsDispatching(
                "The first tab should save its background reply",
                {
                    panel.model
                        .card(card.id)!!
                        .chats
                        .first()
                        .messages
                        .count { it.role == ChatRole.ASSISTANT } == 3
                },
                30,
            )
            assertEquals(secondChat.id, view.card.activeChatId)
            assertEquals(1, view.card.messages.count { it.role == ChatRole.USER })
            panel.model.selectChat(card.id, firstChat)
            assertEquals("First draft", view.input.text)
            panel.model.selectChat(card.id, secondChat.id)
            assertEquals("Second draft", view.input.text)
            assertTrue(store.save(panel.model.session))
            assertEquals(panel.model.card(card.id)!!.chats, store.load(session.id)!!.card(card.id)!!.chats)
            val ask = panel.scope.async { panel.actions.askCard(card.id, "Close question") }
            PlatformTestUtil.waitWithEventsDispatching(
                "The tab to close should start its reply",
                { asked.any { it.last().text == "Close question" } },
                30,
            )
            panel.model.removeChat(card.id, secondChat.id)
            PlatformTestUtil.waitWithEventsDispatching("Closing a tab should cancel its reply", { closedReply.isCompleted }, 30)
            PlatformTestUtil.waitWithEventsDispatching("Closing a tab should finish the request", { ask.isCompleted }, 5)
            assertEquals("The card's chat was closed before it answered.", runInCanvasBackground { ask.await() })
            assertEquals(firstChat, view.card.activeChatId)
            assertEquals("First draft", view.input.text)

            val cardAsk = panel.scope.async { panel.actions.askCard(card.id, "Close question with the card") }
            PlatformTestUtil.waitWithEventsDispatching(
                "The card chat should start its reply",
                { asked.any { it.last().text == "Close question with the card" } },
                30,
            )
            panel.close(card.id)
            PlatformTestUtil.waitWithEventsDispatching("Closing a card should finish the request", { cardAsk.isCompleted }, 5)
            assertEquals("The card's chat was closed before it answered.", runInCanvasBackground { cardAsk.await() })
        } finally {
            Disposer.dispose(panel)
            PlatformTestUtil.waitWithEventsDispatching(
                "Autosave flush should complete",
                { panel.lastFlushJob?.isCompleted != false },
                10,
            )
        }
    }

    fun testFindUsagesJoinsSitesByFileAndTheFileCardListsThemToScrollTo() {
        val file = myFixture.configureByText("Api.java", "class Api { static void work() {} }")
        myFixture.addFileToProject(
            "Client.java",
            "class Client {\n    void run() {\n        Api.work();\n    }\n" +
                (1..60).joinToString("") { "    int f$it;\n" } + "    void again() {\n        Api.work();\n    }\n}",
        )
        val services =
            CanvasSessionServices(null, {
                { Completion("Leaf symbol.", finishReason = FinishReason.COMPLETE) }
            }, summaryTools = { emptyList() }) { _, _ ->
                error("No chat requested")
            }
        val session = CanvasSession.new("Api.java")
        val panel = CanvasSessionPanel(project, sessionFile(file, session), session, services) {}
        try {
            panel.setSize(1400, 900)
            PlatformTestUtil.waitWithEventsDispatching("The root file should load", { panel.ready }, 30)
            val (link, target) = panel.controller.link(panel.controller.source(CANVAS_ROOT)!!, "work")
            val openWork = panel.openSymbol(CANVAS_ROOT, link, target)
            PlatformTestUtil.waitWithEventsDispatching("The work card should open", { openWork.isCompleted }, 30)
            val workCard =
                panel.model.cards
                    .drop(1)
                    .single()
            val workView = panel.cardViews.getValue(workCard.id)

            fun descendants(container: Container): List<java.awt.Component> =
                container.components.flatMap {
                    listOf(it) + if (it is Container) descendants(it) else emptyList()
                }

            fun links(container: Container = workView) = descendants(container).filterIsInstance<com.intellij.ui.components.ActionLink>()

            fun findUsages() = workView.menuActions().single { it.name == "canvas-find-usages" }
            assertEquals("Find usages", findUsages().label)
            findUsages().run()
            PlatformTestUtil.waitWithEventsDispatching("The caller's file should appear on the card", {
                links().any { it.text.startsWith("Client.java") }
            }, 30)
            assertEquals("Hide usages", findUsages().label)
            val files = descendants(workView).filter { it.name == "canvas-usage-file" }
            assertEquals("Both calls in Client.java make one item", 1, files.size)
            assertEquals("Client.java (2)", links(files.single() as Container).single().text)

            links(files.single() as Container).single().doClick()
            PlatformTestUtil.waitWithEventsDispatching("The file card should open with its usage sites", {
                panel.model.cards.size == 3 &&
                    panel.model.cards
                        .last()
                        .usages != null
            }, 30)
            val fileCard = panel.model.cards.last()
            assertEquals(workCard.id, fileCard.parentId)
            assertTrue(fileCard.wholeFile)
            assertTrue(fileCard.text.contains("class Client"))
            assertEquals(listOf(2, 65), fileCard.usages!!.sites.map { it.line })
            assertEquals(listOf("run", "again"), fileCard.usages!!.sites.map { it.owner.substringBefore('(') })

            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            val fileView = panel.cardViews.getValue(fileCard.id)
            val sites =
                descendants(
                    fileView,
                ).filter { it.name == "canvas-usage-site" }.filterIsInstance<com.intellij.ui.components.ActionLink>()
            assertEquals(listOf("Line 3 · Call in run", "Line 66 · Call in again"), sites.map { it.text.substringBefore('(') })
            val pane = fileView.sourcePane!!
            assertEquals(listOf(2, 65), pane.usageSites)
            sites.last().doClick()
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertTrue(
                "The card's source should scroll down to the picked site",
                pane.editor.scrollingModel.visibleArea.y > 0,
            )

            links(fileView).single { it.name == "canvas-clear-usage-sites" }.doClick()
            assertNull(panel.model.card(fileCard.id)!!.usages)
            assertEquals(emptyList<Int>(), pane.usageSites)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testOpenAllUsagesOpensACardForEveryFile() {
        val file = myFixture.configureByText("Api.java", "class Api { static void work() {} }")
        myFixture.addFileToProject("Client.java", "class Client {\n    void run() {\n        Api.work();\n    }\n}")
        myFixture.addFileToProject("Other.java", "class Other {\n    void go() {\n        Api.work();\n    }\n}")
        val services =
            CanvasSessionServices(null, {
                { Completion("Leaf symbol.", finishReason = FinishReason.COMPLETE) }
            }, summaryTools = { emptyList() }) { _, _ ->
                error("No chat requested")
            }
        val session = CanvasSession.new("Api.java")
        val panel = CanvasSessionPanel(project, sessionFile(file, session), session, services) {}
        try {
            panel.setSize(1400, 900)
            PlatformTestUtil.waitWithEventsDispatching("The root file should load", { panel.ready }, 30)
            val (link, target) = panel.controller.link(panel.controller.source(CANVAS_ROOT)!!, "work")
            val openWork = panel.openSymbol(CANVAS_ROOT, link, target)
            PlatformTestUtil.waitWithEventsDispatching("The work card should open", { openWork.isCompleted }, 30)
            val workCard =
                panel.model.cards
                    .drop(1)
                    .single()
            val workView = panel.cardViews.getValue(workCard.id)

            fun descendants(container: Container): List<java.awt.Component> =
                container.components.flatMap {
                    listOf(it) + if (it is Container) descendants(it) else emptyList()
                }

            fun openAll() =
                descendants(workView).filterIsInstance<com.intellij.ui.components.ActionLink>().firstOrNull {
                    it.name == "canvas-open-all-usages"
                }

            workView.menuActions().single { it.name == "canvas-find-usages" }.run()
            PlatformTestUtil.waitWithEventsDispatching("Open all should appear for two files", { openAll() != null }, 30)
            assertEquals("Open all 2 files", openAll()!!.text)

            openAll()!!.doClick()
            PlatformTestUtil.waitWithEventsDispatching("Both file cards should open with their usage sites", {
                panel.model.cards.count { it.usages != null } == 2
            }, 30)
            val fileCards = panel.model.cards.filter { it.usages != null }
            assertTrue(fileCards.all { it.parentId == workCard.id && it.wholeFile })
            assertEquals(setOf("Client.java", "Other.java"), fileCards.map { it.filePath.substringAfterLast('/') }.toSet())
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testDeclaredNamesLeadUpToCallersWhoseCallsLeadBackDown() {
        val file = myFixture.configureByText("Api.java", "interface Shape {}\nclass Api implements Shape {\n    void work() {}\n}")
        myFixture.addFileToProject("Client.java", "class Client { Shape shape; void run() { new Api().work(); } }")
        val canvas = controller(file, CanvasSession.new("Api.java"))
        runInCanvasBackground { canvas.loadRoot() }
        assertTrue(
            "The root file links nested declarations down, not to their callers",
            canvas.source(CANVAS_ROOT)!!.links.none { it.definition },
        )

        fun definition(card: CanvasCard): CanvasLink {
            val source = canvas.source(card.id)!!
            val link = source.links.single { it.definition }
            assertEquals(listOf(source.node), link.targets)
            return link
        }
        val work = canvas.open(CANVAS_ROOT, "work")
        val workName = definition(work)
        assertEquals("work", work.text.substring(workName.range.first, workName.range.last + 1))
        val callers = runInCanvasBackground { canvas.findUsages(workName.targets.single()) }
        val call = callers.usages.single()
        assertEquals(dev.insight.graph.RelationKind.CALL, call.kind)
        assertEquals("run", canvas.node(call.owner)!!.name.substringBefore('('))

        val caller = runInCanvasBackground { canvas.openSymbol(work.id, workName.range.first, workName.range.last + 1, call.owner) }
        assertEquals(work.id, caller.parentId)
        assertEquals(
            "The caller's call leads back down to the declaration",
            workName.targets,
            canvas.link(canvas.source(caller.id)!!, "work").second.let(::listOf),
        )

        val shape = canvas.open(CANVAS_ROOT, "Shape")
        val users = runInCanvasBackground { canvas.findUsages(definition(shape).targets.single()) }
        assertEquals(
            "A type with no body still leads to its users",
            setOf("Api", "shape"),
            users.usages.map { canvas.node(it.owner)!!.name.substringBefore('(') }.toSet(),
        )

        val kotlin = myFixture.addFileToProject("Port.kt", "interface Port\nclass Svc(val port: Port) {\n    fun go() {}\n}")
        val kotlinCanvas = controller(kotlin, CanvasSession.new("Port.kt"))
        runInCanvasBackground { kotlinCanvas.loadRoot() }
        for (name in listOf("Port", "Svc", "go")) {
            val (declared, target) =
                kotlinCanvas.source(CANVAS_ROOT)!!.links.firstNotNullOf { link ->
                    link.targets
                        .firstOrNull { id ->
                            kotlinCanvas.node(id)!!.let {
                                it.name.substringBefore('(') == name &&
                                    (name == "go" || it.kind == dev.insight.graph.SymbolKind.CLASS)
                            }
                        }?.let { link to it }
                }
            val card = runInCanvasBackground { kotlinCanvas.openSymbol(CANVAS_ROOT, declared.range.first, declared.range.last + 1, target) }
            val link = kotlinCanvas.source(card.id)!!.links.singleOrNull { it.definition }
            assertNotNull("The $name card should link its own name to its callers: ${card.text}", link)
            assertEquals(name, card.text.substring(link!!.range.first, link.range.last + 1))
        }
    }

    fun testDefaultExportedFunctionsAreDeclarationsReachedThroughImports() {
        val app =
            myFixture.addFileToProject(
                "App.jsx",
                "const noop = () => {}\nexport default function App({ initialKey, onClose = noop }) {\n  onClose()\n  return initialKey\n}\n",
            )
        val user = myFixture.addFileToProject("main.jsx", "import App from './App'\nexport function main() { App({}) }\n")
        val canvas = controller(app, CanvasSession.new("App.jsx"))
        runInCanvasBackground { canvas.loadRoot() }
        val card = canvas.open(CANVAS_ROOT, "App")
        val name = canvas.source(card.id)!!.links.single { it.definition }
        assertEquals("App", card.text.substring(name.range.first, name.range.last + 1))
        val users = runInCanvasBackground { canvas.findUsages(name.targets.single()) }
        assertEquals(
            "main",
            canvas.node(users.usages.single { it.kind == dev.insight.graph.RelationKind.CALL }.owner)!!.name.substringBefore('('),
        )

        val importer = controller(user, CanvasSession.new("main.jsx"))
        runInCanvasBackground { importer.loadRoot() }
        val (_, target) = importer.link(importer.source(CANVAS_ROOT)!!, "App")
        assertEquals(
            "The import leads to the function, not the export statement",
            dev.insight.graph.SymbolKind.FUNCTION,
            importer.node(target)!!.kind,
        )
    }

    fun testImportsParametersAndTypeScriptBindingsStayClickableAcrossCards() {
        myFixture.addFileToProject(
            "types.ts",
            """
            export interface Config {
                host: string;
            }
            export class Router {
                dispatch(config: Config): string {
                    return config.host;
                }
            }
            """.trimIndent(),
        )
        val tsFile =
            myFixture.configureByText(
                "app.ts",
                """
                import { Config, Router } from './types';

                export function start(config: Config, router: Router): string {
                    return router.dispatch(config);
                }
                """.trimIndent(),
            )
        val canvas = controller(tsFile, CanvasSession.new("app.ts"))
        val root = runInCanvasBackground { canvas.loadRoot() }
        val importEnd = root.text.indexOf('\n')
        val importLinks = root.links.filter { it.range.last < importEnd }
        val importedNames = importLinks.flatMap { it.targets }.mapNotNull { canvas.node(it)?.name?.substringBefore('(') }.toSet()
        assertTrue(
            "Imports in the root file should link to their target declarations and file: $importedNames",
            importedNames.containsAll(setOf("Config", "Router", "types.ts")),
        )

        val startCard = canvas.open(CANVAS_ROOT, "start")
        val paramLink =
            canvas.source(startCard.id)!!.links.first {
                startCard.text.substring(it.range.first, it.range.last + 1) == "config" &&
                    it.targets.any { id -> canvas.node(id)?.kind == dev.insight.graph.SymbolKind.PARAMETER }
            }
        val paramId = paramLink.targets.first { canvas.node(it)?.kind == dev.insight.graph.SymbolKind.PARAMETER }
        val paramCard = runInCanvasBackground { canvas.openSymbol(startCard.id, paramLink.range.first, paramLink.range.last + 1, paramId) }
        val paramSource = canvas.source(paramCard.id)!!
        val paramCardTargets =
            paramSource.links
                .flatMap { it.targets }
                .mapNotNull {
                    canvas
                        .node(it)
                        ?.name
                        ?.substringBefore('(')
                        ?.substringBefore(':')
                        ?.trim()
                }.toSet()
        assertTrue(
            "Opening a parameter card should keep its type, sibling parameters and enclosing function clickable: $paramCardTargets",
            paramCardTargets.containsAll(setOf("start", "Config", "router", "Router")),
        )
    }

    fun testPanelSummarizesGapsAndAnswersGraphQuestions() {
        val file = myFixture.configureByText("Flow.java", source)
        val prompts = java.util.Collections.synchronizedList(mutableListOf<String>())
        val services =
            CanvasSessionServices(null, {
                { request ->
                    prompts += request.messages.joinToString("\n") { it.content }
                    Completion("Sets x to one.", finishReason = FinishReason.COMPLETE)
                }
            }, summaryTools = { emptyList() }) { _, _ -> error("No chat requested") }
        val session = CanvasSession.new("Flow.java")
        val panel = CanvasSessionPanel(project, sessionFile(file, session), session, services) {}
        try {
            panel.setSize(1400, 900)
            PlatformTestUtil.waitWithEventsDispatching("The root file should be shown", { panel.ready }, 30)

            fun open(
                parentId: String,
                name: String,
            ): CanvasCard {
                val (link, target) = panel.controller.link(panel.controller.source(parentId)!!, name)
                val job = panel.openSymbol(parentId, link, target)
                PlatformTestUtil.waitWithEventsDispatching("The card should open", { job.isCompleted }, 30)
                return panel.model.cards.last()
            }
            val entry = open(CANVAS_ROOT, "entry")
            val helper = open(entry.id, "helper")

            // Gaps: the helper's body is code between symbols, summarized on request and shown above its lines.
            val view = panel.cardViews.getValue(helper.id)
            val source = panel.controller.source(helper.id)!!
            assertTrue(source.gaps.isNotEmpty())
            val menu = { view.menuActions().associateBy { it.name } }
            assertTrue(menu().getValue("canvas-summarize-gaps").enabled)
            assertNull(menu()["canvas-clear-gaps"])
            panel.summarizeGaps(helper.id)
            PlatformTestUtil.waitWithEventsDispatching(
                "The gaps should be summarized",
                {
                    !panel.summarizingGaps(helper.id) &&
                        panel.model
                            .card(helper.id)!!
                            .gapSummaries
                            .isNotEmpty()
                },
                30,
            )
            val gaps = panel.model.card(helper.id)!!.gapSummaries
            assertTrue(gaps.all { it.text == "Sets x to one." })
            assertTrue(prompts.any { it.contains("int x = 1;") })
            assertTrue(
                gaps.any { gap ->
                    (gap.first..gap.last).any { source.text.split('\n')[it - source.firstLine].contains("int x = 1;") }
                },
            )
            assertEquals(gaps, view.sourcePane!!.gapSummaries)
            assertEquals(
                gaps.size,
                view.sourcePane!!
                    .editor.inlayModel
                    .getBlockElementsInRange(0, source.text.length)
                    .size,
            )
            assertFalse("Every gap is summarized", menu().getValue("canvas-summarize-gaps").enabled)
            menu().getValue("canvas-clear-gaps").run()
            assertTrue(
                panel.model
                    .card(helper.id)!!
                    .gapSummaries
                    .isEmpty(),
            )
            assertTrue(
                view.sourcePane!!
                    .editor.inlayModel
                    .getBlockElementsInRange(0, source.text.length)
                    .isEmpty(),
            )

            panel.cardViews.getValue(entry.id).requestSummary()
            PlatformTestUtil.waitWithEventsDispatching(
                "The entry card should be summarized",
                { panel.model.card(entry.id)!!.summary != null },
                30,
            )
            // The chats' graph tools read the explored graph without changing the canvas.
            val graph = panel.actions.graph!!
            val entryId = panel.controller.source(entry.id)!!.node!!
            val helperId = panel.controller.link(panel.controller.source(entry.id)!!, "helper").second
            assertTrue(graph.findSymbols("helper", null, 10).startsWith("#$helperId function helper"))
            val inspected = runInCanvasBackground { graph.inspect(entryId) }
            assertTrue(inspected, inspected.contains("Calls (1):\n  #$helperId function helper"))
            assertTrue(inspected, inspected.contains("Summary (model-written): Sets x to one."))
            assertEquals("Chain 1: #$entryId entry() → #$helperId helper()", graph.callPaths(entryId, emptyList(), helperId, 8))
            assertEquals(3, panel.model.cards.size)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testBoardAssistantDividerCanShrinkTheChatAfterWideningIt() {
        val file = myFixture.configureByText("Flow.java", source)
        val session = CanvasSession.new("Flow.java")
        val properties = PropertiesComponent.getInstance(project)
        val applicationProperties = PropertiesComponent.getInstance()
        val openKey = "insight.canvas.assistant.open"
        val splitKey = "insight.canvas.assistant.split"
        val savedOpen = properties.getValue(openKey)
        val savedProportion = applicationProperties.getValue(splitKey)
        val services =
            CanvasSessionServices(
                null,
                { error("No summary requested") },
                assistantBackend = { _, _, _ -> error("No assistant reply requested") },
            ) { _, _ -> error("No card reply requested") }
        val panel = CanvasSessionPanel(project, sessionFile(file, session), session, services) {}
        try {
            panel.setSize(1400, 900)
            panel.toggleAssistant(open = true, focus = false)
            val assistant = panel.assistantView!!
            assistant.input.text = "Half a question"

            panel.doLayout()
            val split = assistant.parent as OnePixelSplitter
            split.proportion = 0.45f
            layoutZoomContent(split)
            // Remeasure the wrapped input at the new width.
            assistant.doLayout()
            val wideWidth = assistant.width
            assertTrue("The divider should allow the assistant to shrink", split.getMinProportion(false) <= 0.30f)
            split.proportion = 0.7f
            split.doLayout()
            assertTrue("The assistant should be narrower after moving the divider right", assistant.width < wideWidth)
        } finally {
            Disposer.dispose(panel)
            applicationProperties.setValue(splitKey, savedProportion)
            properties.setValue(openKey, savedOpen)
        }
    }

    fun testBoardAssistantPanelKeepsItsConversationAndDrivesTheCanvas() {
        val file = myFixture.configureByText("Flow.java", source)
        val session = CanvasSession.new("Flow.java")
        val properties = PropertiesComponent.getInstance(project)
        properties.unsetValue("insight.canvas.assistant.open")
        val seen = mutableListOf<CanvasViewState>()
        val cardTurn = CompletableDeferred<Unit>()
        var holdCardChat = false
        val services =
            CanvasSessionServices(
                null,
                { error("No summary requested") },
                summaryTools = { emptyList() },
                assistantBackend = { _, view, _ ->
                    object : ChatBackend {
                        override suspend fun reply(
                            messages: List<ChatMessage>,
                            onToolCall: suspend (ToolCallEvent) -> Unit,
                        ): String {
                            if (messages.last().text == "Restart while busy") awaitCancellation()
                            seen += view()
                            return "Start at card root."
                        }
                    }
                },
            ) { _, _ ->
                object : ChatBackend {
                    override suspend fun reply(
                        messages: List<ChatMessage>,
                        onToolCall: suspend (ToolCallEvent) -> Unit,
                    ): String {
                        if (holdCardChat) {
                            cardTurn.complete(Unit)
                            awaitCancellation()
                        }
                        return "Card answer"
                    }
                }
            }
        val panel = CanvasSessionPanel(project, sessionFile(file, session), session, services) {}
        try {
            panel.setSize(1400, 900)
            PlatformTestUtil.waitWithEventsDispatching("The root file should be shown", { panel.ready }, 30)
            assertFalse("The assistant starts hidden", panel.assistantOpen)
            panel.toggleAssistant()
            assertTrue(panel.assistantOpen)
            assertTrue(properties.getBoolean("insight.canvas.assistant.open", false))
            val assistant = panel.assistantView!!

            assistant.input.text = "Half a question"
            assertEquals("Half a question", panel.model.session.assistant.draft)
            assistant.send("How is entry used?")
            PlatformTestUtil.waitWithEventsDispatching("The assistant should answer", { !assistant.chat.busy }, 30)
            assertEquals(
                listOf(ChatRole.USER to "How is entry used?", ChatRole.ASSISTANT to "Start at card root."),
                panel.model.session.assistant.messages
                    .filter { it.role != ChatRole.NOTICE }
                    .map { it.role to it.text },
            )

            fun named(
                container: Container,
                name: String,
            ): List<java.awt.Component> =
                container.components.flatMap { child ->
                    listOfNotNull(child.takeIf { it.name == name }) + ((child as? Container)?.let { named(it, name) } ?: emptyList())
                }

            fun linkedPanes(container: Container): List<LinkedTextPane> =
                container.components.flatMap { child ->
                    listOfNotNull(child as? LinkedTextPane) + ((child as? Container)?.let { linkedPanes(it) } ?: emptyList())
                }

            fun cardLink(id: String) =
                linkedPanes(assistant).firstNotNullOfOrNull { pane ->
                    pane.renderedLinks
                        .firstOrNull {
                            it.externalUrl ==
                                "$CARD_LINK_PREFIX$id"
                        }?.let { pane to it }
                }
            PlatformTestUtil.waitWithEventsDispatching(
                "The reply links the card it names in its text",
                { cardLink(CANVAS_ROOT) != null },
                30,
            )
            assertTrue("No separate strip of card links", named(assistant, "canvas-assistant-card").isEmpty())

            // Following the link zooms a zoomed out canvas in to 100% and focuses the card.
            panel.zoomTo(0.25)
            val (pane, rootLink) = cardLink(CANVAS_ROOT)!!
            pane.activateLink(rootLink)
            PlatformTestUtil.waitWithEventsDispatching("The canvas should zoom in to the card", {
                panel.zoom == 1.0 &&
                    panel.focusedCard == CANVAS_ROOT
            }, 30)

            val (link, target) = panel.controller.link(panel.controller.source(CANVAS_ROOT)!!, "entry")
            val job = panel.openSymbol(CANVAS_ROOT, link, target)
            PlatformTestUtil.waitWithEventsDispatching("The card should open", { job.isCompleted }, 30)
            val entry = panel.model.cards.last()
            runInCanvasBackground { panel.actions.focus(entry.id, null) }
            assertEquals(entry.id, panel.focusedCard)
            assertEquals(entry.id, panel.viewState.focusedCardId)
            // Headless, nothing lays the panel out on its own.
            layoutZoomContent(panel)
            PlatformTestUtil.waitWithEventsDispatching(
                { "The focused card should be in view: ${panel.viewState}" },
                { entry.id in panel.viewState.visibleCardIds },
                10,
            )
            assistant.send("And here?")
            PlatformTestUtil.waitWithEventsDispatching("The assistant should answer again", { !assistant.chat.busy && seen.size == 2 }, 30)
            assertEquals("The backend reads the view state", entry.id, seen.last().focusedCardId)

            assertEquals("Card answer", runInCanvasBackground { panel.actions.askCard(entry.id, "Why?") })
            assertEquals(
                "Card answer",
                panel.model
                    .card(entry.id)!!
                    .messages
                    .last()
                    .text,
            )
            assertNull(assistant.activity)

            // Stopping the asker shows the wait until then and stops the card chat's turn it started.
            holdCardChat = true
            val asking = panel.scope.async { panel.actions.askCard(entry.id, "Hold on?") }
            PlatformTestUtil.waitWithEventsDispatching("The card chat should start", { cardTurn.isCompleted }, 30)
            PlatformTestUtil.waitWithEventsDispatching("The wait should show", { assistant.activity != null }, 30)
            val cardChat = panel.cardViews.getValue(entry.id).chat
            assertTrue(cardChat.replying)
            asking.cancel()
            PlatformTestUtil.waitWithEventsDispatching("The card chat should stop", { !cardChat.replying && asking.isCompleted }, 30)
            PlatformTestUtil.waitWithEventsDispatching("The wait should end", { assistant.activity == null }, 30)

            assistant.send("Restart while busy")
            assertTrue(assistant.chat.busy)
            assistant.clear()
            assertFalse(assistant.chat.busy)
            assertEquals(listOf(CANVAS_ASSISTANT_WELCOME), assistant.chat.messages.map { it.text })
            assertTrue(
                panel.model.session.assistant.messages
                    .none { it.role == ChatRole.USER },
            )
            panel.toggleAssistant()
            assertFalse(panel.assistantOpen)
            assertFalse(properties.getBoolean("insight.canvas.assistant.open", false))
        } finally {
            properties.unsetValue("insight.canvas.assistant.open")
            Disposer.dispose(panel)
        }
    }
}
