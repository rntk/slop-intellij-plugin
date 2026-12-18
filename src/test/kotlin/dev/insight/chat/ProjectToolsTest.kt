package dev.insight.chat

import com.google.gson.JsonParser
import com.intellij.openapi.application.EDT
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.ChatTool
import dev.insight.agent.ProjectSandbox
import dev.insight.agent.ToolInputException
import dev.insight.agent.projectContextTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.nio.file.Files

@Suppress("ktlint:standard:function-naming")
class ProjectToolsTest : BasePlatformTestCase() {
    private fun sandboxTools(root: com.intellij.openapi.vfs.VirtualFile): List<ChatTool> =
        projectContextTools(ProjectSandbox(project) { root })

    private fun call(
        name: String,
        arguments: String,
        tools: List<ChatTool>? = null,
    ): String {
        // Tools can switch to the EDT; blocking it with runBlocking deadlocks those calls.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        var result: Result<String>? = null
        val job =
            scope.launch {
                result =
                    runCatching {
                        (
                            tools ?: projectTools(
                                project,
                            )
                        ).single { it.definition.name == name }.call(JsonParser.parseString(arguments).asJsonObject)
                    }
            }
        try {
            PlatformTestUtil.waitWithEventsDispatching("$name should finish", { job.isCompleted }, 5)
            return result!!.getOrThrow()
        } finally {
            scope.cancel()
        }
    }

    private fun invalid(
        name: String,
        arguments: String,
        tools: List<ChatTool>? = null,
    ): String =
        org.junit.Assert
            .assertThrows(ToolInputException::class.java) { call(name, arguments, tools) }
            .message!!

    override fun setUp() {
        super.setUp()
        myFixture.addFileToProject("app/Main.kt", "fun main() {\n    greet(\"World\")\n}\n")
        myFixture.addFileToProject("app/Greeter.kt", "fun greet(name: String) = println(\"Hello, \$name\")\n")
        myFixture.addFileToProject("docs/notes.md", "Greeting conventions\n")
    }

    fun `test tool definitions are valid function schemas`() {
        val tools = projectTools(project)
        assertEquals(listOf("list_files", "read_file", "search_text", "open_file", "point_to_code"), tools.map { it.definition.name })
        tools.forEach { assertEquals("object", it.definition.parameters["type"].asString) }
    }

    fun `test list files returns project relative paths with filters and limits`() {
        assertEquals("app/Greeter.kt\napp/Main.kt\ndocs/notes.md", call("list_files", "{}"))
        assertEquals("app/Greeter.kt\napp/Main.kt", call("list_files", """{"directory":"app"}"""))
        assertEquals("docs/notes.md", call("list_files", """{"glob":"*.md"}"""))
        assertEquals("app/Greeter.kt\n[2 more files not shown.]", call("list_files", """{"max_results":"1"}"""))
        assertEquals("No matching files.", call("list_files", """{"glob":"*.java"}"""))
        assertTrue(invalid("list_files", """{"directory":"app/Main.kt"}""").contains("not a directory"))
    }

    fun `test read file returns numbered line ranges`() {
        assertEquals(
            "app/Main.kt (lines 1-4 of 4)\n1| fun main() {\n2|     greet(\"World\")\n3| }\n4| ",
            call("read_file", """{"path":"app/Main.kt"}"""),
        )
        assertEquals(
            "app/Main.kt (lines 2-2 of 4)\n2|     greet(\"World\")",
            call("read_file", """{"path":"./app/Main.kt","start_line":2,"end_line":2}"""),
        )
        assertTrue(invalid("read_file", """{"path":"app/Main.kt","start_line":9}""").contains("only 4 lines"))
        assertTrue(invalid("read_file", """{"path":"app"}""").contains("directory"))
        assertTrue(invalid("read_file", "{}").contains("path is required"))
        assertTrue(invalid("read_file", """{"path":"app/Main.kt","start_line":"two"}""").contains("integer"))
    }

    fun `test default read range is eighty lines`() {
        myFixture.addFileToProject("app/Long.txt", (1..150).joinToString("\n") { "line $it" })
        val result = call("read_file", """{"path":"app/Long.txt"}""")
        assertTrue(result.startsWith("app/Long.txt (lines 1-80 of 150)"))
        assertTrue(result.endsWith("80| line 80"))
        assertFalse(result.contains("81|"))
    }

    fun `test paths outside the project are rejected`() {
        assertTrue(invalid("read_file", """{"path":"app/../../etc/passwd"}""").contains(".."))
        assertTrue(invalid("read_file", """{"path":"missing.kt"}""").contains("No project file"))
        assertTrue(invalid("read_file", """{"path":"/etc/passwd"}""").contains("outside the project directory"))
        assertTrue(invalid("read_file", """{"path":"C:\\Windows\\win.ini"}""").contains("outside the project directory"))
        assertTrue(invalid("read_file", """{"path":"~/.ssh/id_rsa"}""").contains("Home-relative"))
        assertTrue(invalid("read_file", """{"path":"file:///etc/passwd"}""").contains("URLs"))
        assertTrue(invalid("read_file", """{"path":"app/Main.kt\u0000.png"}""").contains("control characters"))
        assertTrue(invalid("list_files", """{"directory":"/"}""").contains("outside the project directory"))
        assertTrue(invalid("search_text", """{"query":"root","directory":".."}""").contains(".."))
        assertTrue(invalid("open_file", """{"path":"/etc/hosts"}""").contains("outside the project directory"))
    }

    fun `test credential filenames are excluded from project tools`() {
        val paths =
            listOf(
                ".env.local",
                "app/ca.PEM",
                "app/signing.key",
                "app/id_rsa_backup",
                ".env.d/config.txt",
                ".ssh/id_ed25519",
                ".aws/credentials",
                ".git/config",
                ".idea/workspace.xml",
                "app/.npmrc",
                "app/release.jks",
                "infra/prod.tfstate",
            )
        for (path in paths) myFixture.addFileToProject(path, "credential-marker")
        myFixture.addFileToProject("app/config.txt", "credential-marker")

        assertEquals("app/Greeter.kt\napp/Main.kt\napp/config.txt\ndocs/notes.md", call("list_files", "{}"))
        assertEquals("app/config.txt:1: credential-marker", call("search_text", """{"query":"credential-marker"}"""))
        for (path in paths) {
            assertTrue(path, invalid("read_file", """{"path":"$path"}""").contains("credentials"))
            assertTrue(path, invalid("open_file", """{"path":"$path"}""").contains("credentials"))
        }
        assertTrue(invalid("list_files", """{"directory":".env.d"}""").contains("credentials"))
        assertTrue(invalid("search_text", """{"query":"x","directory":".git"}""").contains("credentials"))
    }

    fun `test symlinks cannot leave a project directory on disk`() {
        val base = Files.createTempDirectory("insight-sandbox")
        try {
            val project = Files.createDirectories(base.resolve("project"))
            val outside = Files.createDirectories(base.resolve("outside"))
            Files.writeString(outside.resolve("secret.txt"), "outside-secret")
            Files.createDirectories(project.resolve("app"))
            Files.writeString(project.resolve("app/A.kt"), "fun a() = inside()\n")
            Files.createSymbolicLink(project.resolve("leak.txt"), outside.resolve("secret.txt"))
            Files.createSymbolicLink(project.resolve("leak-dir"), outside)
            Files.createSymbolicLink(project.resolve("up"), base)
            Files.createSymbolicLink(project.resolve("alias.kt"), project.resolve("app/A.kt"))
            val sessions = Files.createDirectories(project.resolve(".insight/canvas-sessions"))
            Files.writeString(sessions.resolve("session.txt"), "private-token")
            Files.createSymbolicLink(project.resolve("session-alias.txt"), sessions.resolve("session.txt"))
            Files.createSymbolicLink(project.resolve("sessions-alias"), sessions)
            Files.createDirectories(project.resolve("keys"))
            Files.writeString(project.resolve("keys/id_ed25519"), "private-key")
            Files.createSymbolicLink(project.resolve("key-alias.txt"), project.resolve("keys/id_ed25519"))
            val root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(project)!!
            root.refresh(false, true)
            PsiTestUtil.addContentRoot(module, root)
            val tools = sandboxTools(root)
            try {
                val listed = call("list_files", "{}", tools)
                assertEquals("alias.kt\napp/A.kt", listed)
                for (path in listOf("leak.txt", "leak-dir/secret.txt", "up/outside/secret.txt", "$outside/secret.txt")) {
                    assertTrue(path, invalid("read_file", """{"path":"$path"}""", tools).contains("outside the project directory"))
                }
                assertTrue(invalid("list_files", """{"directory":"leak-dir"}""", tools).contains("outside the project directory"))
                for (path in listOf("session-alias.txt", "sessions-alias/session.txt")) {
                    assertTrue(path, invalid("read_file", """{"path":"$path"}""", tools).contains("private Insight data"))
                }
                assertTrue(invalid("read_file", """{"path":"key-alias.txt"}""", tools).contains("credentials"))
                for (secret in listOf("outside-secret", "private-token", "private-key")) {
                    assertEquals("No matches for '$secret'.", call("search_text", """{"query":"$secret"}""", tools))
                }
                // Symlinks that stay inside the project and absolute paths inside it remain readable.
                assertEquals(
                    "alias.kt (lines 1-1 of 2)\n1| fun a() = inside()",
                    call("read_file", """{"path":"alias.kt","end_line":1}""", tools),
                )
                assertEquals(
                    "app/A.kt (lines 1-1 of 2)\n1| fun a() = inside()",
                    call("read_file", """{"path":"${root.path}/app/A.kt","end_line":1}""", tools),
                )
            } finally {
                ModuleRootModificationUtil.updateModel(module) { model ->
                    model.contentEntries.firstOrNull { it.file == root }?.let(model::removeContentEntry)
                }
            }
        } finally {
            base.toFile().deleteRecursively()
        }
    }

    fun `test whole project walks only eligible nested content roots`() {
        val directory = Files.createTempDirectory("insight-nested-roots")
        try {
            val paths = listOf("modules/one", "modules/two", ".ssh/private")
            for (path in paths) {
                Files.writeString(Files.createDirectories(directory.resolve(path)).resolve("App.kt"), "fun nested() {}")
            }
            Files.writeString(directory.resolve("Unindexed.kt"), "fun nested() {}")
            Files.writeString(directory.resolve("modules/one/.env"), "nested")
            val root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(directory)!!
            root.refresh(false, true)
            val roots = paths.map { root.findFileByRelativePath(it)!! }
            try {
                roots.forEach { PsiTestUtil.addContentRoot(module, it) }
                val tools = sandboxTools(root)
                val expected = "modules/one/App.kt\nmodules/two/App.kt"
                assertEquals(expected, call("list_files", "{}", tools))
                assertEquals(expected, call("list_files", """{"directory":"."}""", tools))
                assertEquals(
                    "modules/one/App.kt:1: fun nested() {}\nmodules/two/App.kt:1: fun nested() {}",
                    call("search_text", """{"query":"nested"}""", tools),
                )
            } finally {
                ModuleRootModificationUtil.updateModel(module) { model ->
                    model.contentEntries.filter { it.file in roots }.forEach(model::removeContentEntry)
                }
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    fun `test content roots outside the project directory are unavailable`() {
        val directory = Files.createTempDirectory("insight-external-root")
        Files.createDirectories(directory.resolve("src"))
        Files.writeString(directory.resolve("src/App.kt"), "fun external() {}\n")
        val root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(directory)!!
        root.refresh(false, true)
        PsiTestUtil.addContentRoot(module, root)
        try {
            assertEquals("No matching files.", call("list_files", """{"glob":"App.kt"}"""))
            assertEquals("No matches for 'external'.", call("search_text", """{"query":"external"}"""))
            for (tool in listOf("read_file", "open_file")) {
                assertTrue(invalid(tool, """{"path":"${root.path}/src/App.kt"}""").contains("outside the project directory"))
            }
            assertTrue(invalid("list_files", """{"directory":"${root.path}/src"}""").contains("outside the project directory"))
        } finally {
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.contentEntries.filter { it.file == root }.forEach(model::removeContentEntry)
            }
            directory.toFile().deleteRecursively()
        }
    }

    fun `test search text finds case insensitive matches`() {
        assertEquals(
            "app/Greeter.kt:1: fun greet(name: String) = println(\"Hello, \$name\")\napp/Main.kt:2: greet(\"World\")\ndocs/notes.md:1: Greeting conventions",
            call("search_text", """{"query":"GREET"}"""),
        )
        assertEquals("app/Main.kt:2: greet(\"World\")", call("search_text", """{"query":"world","glob":"*.kt"}"""))
        assertTrue(call("search_text", """{"query":"greet","max_results":1}""").endsWith("[More matches not shown; narrow the search.]"))
        assertEquals("No matches for 'absent'.", call("search_text", """{"query":"absent"}"""))
    }

    fun `test search text supports regular expressions`() {
        assertEquals(
            "app/Greeter.kt:1: fun greet(name: String) = println(\"Hello, \$name\")",
            call("search_text", """{"query":"^fun\\s+GREET\\(","regex":true}"""),
        )
        assertEquals("No matches for 'greet\\('.", call("search_text", """{"query":"greet\\(","regex":"true","glob":"*.md"}"""))
        assertTrue(invalid("search_text", """{"query":"greet(","regex":true}""").contains("regular expression"))
        assertTrue(invalid("search_text", """{"query":"greet","regex":"yes"}""").contains("true or false"))
    }

    fun `test search text prefilters via index while preserving substrings short queries and unsaved edits`() {
        val files = dev.insight.agent.ProjectSandbox(project)
        val all =
            com.intellij.openapi.application.ReadAction.compute<List<Pair<com.intellij.openapi.vfs.VirtualFile, String>>, Throwable> {
                val raw = files.contentFiles(null, null).map { it to files.display(it) }
                dev.insight.agent.prefilterSearchCandidates(project, raw, null, "World", regex = false)
            }
        assertEquals(listOf("app/Main.kt"), all.map { it.second })

        // Mid-word substring and short (<3 char) queries still match across all relevant files.
        assertEquals(
            "app/Greeter.kt:1: fun greet(name: String) = println(\"Hello, \$name\")\napp/Main.kt:2: greet(\"World\")\ndocs/notes.md:1: Greeting conventions",
            call("search_text", """{"query":"ree"}"""),
        )
        assertEquals(
            "app/Greeter.kt:1: fun greet(name: String) = println(\"Hello, \$name\")\napp/Main.kt:1: fun main() {",
            call("search_text", """{"query":"un"}"""),
        )

        // Unsaved editor edits are included even when not yet reflected in the on-disk index.
        val notes =
            com.intellij.openapi.application.ReadAction.compute<com.intellij.openapi.vfs.VirtualFile, Throwable> {
                files.resolve("docs/notes.md")
            }
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
            val doc =
                com.intellij.openapi.fileEditor.FileDocumentManager
                    .getInstance()
                    .getDocument(notes)!!
            doc.insertString(doc.textLength, "\nunsaved_marker_xyz\n")
        }
        assertEquals(
            "docs/notes.md:3: unsaved_marker_xyz",
            call("search_text", """{"query":"unsaved_marker_xyz"}"""),
        )
    }

    fun `test open file shows the location in the editor`() {
        assertEquals(
            "Opened app/Main.kt at line 2 in the user's editor.",
            call("open_file", """{"path":"app/Main.kt","line":2,"column":5}"""),
        )
        val editor =
            com.intellij.openapi.fileEditor.FileEditorManager
                .getInstance(project)
                .selectedTextEditor!!
        assertEquals("app/Main.kt", editor.virtualFile.path.substringAfter("/src/"))
        assertEquals(
            com.intellij.openapi.editor
                .LogicalPosition(1, 4),
            editor.caretModel.logicalPosition,
        )
        assertFalse(editor.selectionModel.hasSelection())

        assertEquals(
            "Opened app/Main.kt at lines 1-3 in the user's editor.",
            call("open_file", """{"path":"app/Main.kt","line":1,"end_line":3}"""),
        )
        assertEquals("fun main() {\n    greet(\"World\")\n}", editor.selectionModel.selectedText)

        // Columns past the end of the line stop at the line end.
        call("open_file", """{"path":"app/Greeter.kt","column":500}""")
        val greeter =
            com.intellij.openapi.fileEditor.FileEditorManager
                .getInstance(project)
                .selectedTextEditor!!
        assertEquals(greeter.document.getLineEndOffset(0), greeter.caretModel.offset)

        assertTrue(invalid("open_file", """{"path":"app/Main.kt","line":9}""").contains("only 4 lines"))
        assertTrue(invalid("open_file", """{"path":"app/Main.kt","line":3,"end_line":2}""").contains("end_line"))
        assertTrue(invalid("open_file", """{"path":"app"}""").contains("directory"))
        assertTrue(invalid("open_file", """{"path":"missing.kt"}""").contains("No project file"))
    }
}
