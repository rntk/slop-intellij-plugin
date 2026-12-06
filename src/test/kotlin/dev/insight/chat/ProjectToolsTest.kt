package dev.insight.chat

import com.google.gson.JsonParser
import com.intellij.openapi.application.EDT
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.ToolInputException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.nio.file.Files

@Suppress("ktlint:standard:function-naming")
class ProjectToolsTest : BasePlatformTestCase() {
    private fun call(
        name: String,
        arguments: String,
    ): String {
        // Tools can switch to the EDT; blocking it with runBlocking deadlocks those calls.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        var result: Result<String>? = null
        val job =
            scope.launch {
                result =
                    runCatching {
                        projectTools(project).single { it.definition.name == name }.call(JsonParser.parseString(arguments).asJsonObject)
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
    ): String =
        org.junit.Assert
            .assertThrows(ToolInputException::class.java) { call(name, arguments) }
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
    }

    fun `test credential filenames are excluded from project tools`() {
        val paths = listOf(".env.local", "app/ca.PEM", "app/signing.key", "app/id_rsa_backup", ".env.d/config.txt")
        for (path in paths) myFixture.addFileToProject(path, "credential-marker")
        myFixture.addFileToProject("app/config.txt", "credential-marker")

        assertEquals("app/Greeter.kt\napp/Main.kt\napp/config.txt\ndocs/notes.md", call("list_files", "{}"))
        assertEquals("app/config.txt:1: credential-marker", call("search_text", """{"query":"credential-marker"}"""))
        for (path in paths) {
            assertTrue(invalid("read_file", """{"path":"$path"}""").contains("credential filename"))
        }
        assertTrue(invalid("list_files", """{"directory":".env.d"}""").contains("credential filename"))
    }

    fun `test private data is hidden through file and directory symlinks`() {
        val directory = Files.createTempDirectory("insight-private-links")
        try {
            val sessions = Files.createDirectories(directory.resolve(".insight/canvas-sessions"))
            val session = Files.writeString(sessions.resolve("session.txt"), "private-token")
            Files.createSymbolicLink(directory.resolve("session-alias.txt"), session)
            Files.createSymbolicLink(directory.resolve("sessions-alias"), sessions)
            val root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(directory)!!
            root.refresh(false, true)
            PsiTestUtil.addContentRoot(module, root)
            try {
                for (path in listOf("session-alias.txt", "sessions-alias/session.txt")) {
                    assertTrue(invalid("read_file", """{"path":"$path"}""").contains("private Insight data"))
                }
                assertTrue(invalid("list_files", """{"directory":"sessions-alias"}""").contains("private Insight data"))
                assertEquals("No matches for 'private-token'.", call("search_text", """{"query":"private-token"}"""))
                assertFalse(call("list_files", "{}").contains("-alias"))
            } finally {
                ModuleRootModificationUtil.updateModel(module) { model ->
                    model.contentEntries.firstOrNull { it.file == root }?.let(model::removeContentEntry)
                }
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    fun `test independently rooted modules with the same layout resolve to their own files`() {
        val directories = listOf("insight-root-a", "insight-root-b").map { Files.createTempDirectory(it) }
        val roots =
            directories.mapIndexed { index, directory ->
                Files.createDirectories(directory.resolve("src"))
                Files.writeString(directory.resolve("src/App.kt"), "fun app$index() {}\n")
                LocalFileSystem.getInstance().refreshAndFindFileByNioFile(directory)!!.also {
                    it.refresh(false, true)
                    PsiTestUtil.addContentRoot(module, it)
                }
            }
        val (a, b) = roots.map { it.path }
        try {
            val listed = call("list_files", """{"glob":"App.kt"}""").lines()
            assertEquals(listOf("$a/src/App.kt", "$b/src/App.kt").sorted(), listed)
            // An absolute path names its own root's file, never an earlier root's file at the same relative path.
            assertEquals("$b/src/App.kt (lines 1-1 of 2)\n1| fun app1() {}", call("read_file", """{"path":"$b/src/App.kt","end_line":1}"""))
            assertEquals("$a/src/App.kt (lines 1-1 of 2)\n1| fun app0() {}", call("read_file", """{"path":"$a/src/App.kt","end_line":1}"""))
            assertEquals("$b/src/App.kt", call("list_files", """{"directory":"$b/src"}"""))
            assertEquals("Opened $b/src/App.kt at line 1 in the user's editor.", call("open_file", """{"path":"$b/src/App.kt"}"""))
            assertEquals(
                "$b/src/App.kt",
                com.intellij.openapi.fileEditor.FileEditorManager
                    .getInstance(project)
                    .selectedTextEditor!!
                    .virtualFile.path,
            )
            // A relative path in several roots is rejected with round-trippable choices.
            val ambiguous = invalid("read_file", """{"path":"src/App.kt"}""")
            assertTrue(ambiguous, "several content roots" in ambiguous && "$a/src/App.kt" in ambiguous && "$b/src/App.kt" in ambiguous)
            assertTrue(invalid("list_files", """{"directory":"src"}""").contains("several content roots"))
            // Unless one of them is the project's own file displayed with that path.
            myFixture.addFileToProject("src/App.kt", "fun project() {}\n")
            assertEquals("src/App.kt (lines 1-1 of 2)\n1| fun project() {}", call("read_file", """{"path":"src/App.kt","end_line":1}"""))
            assertTrue(invalid("read_file", """{"path":"$b/src/Missing.kt"}""").contains("No project file"))
        } finally {
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.contentEntries.filter { it.file in roots }.forEach(model::removeContentEntry)
            }
            directories.forEach { it.toFile().deleteRecursively() }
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
        val files = dev.insight.agent.ProjectFiles(project)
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
