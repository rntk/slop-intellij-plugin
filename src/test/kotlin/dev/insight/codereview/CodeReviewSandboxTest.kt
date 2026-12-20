package dev.insight.codereview

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.EscapingProject
import dev.insight.agent.findSourceFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert
import java.nio.file.Files
import java.nio.file.Path

/** Code review capture reads only files the project sandbox allows, even for a scope the user picked. */
class CodeReviewSandboxTest : BasePlatformTestCase() {
    private lateinit var disk: EscapingProject

    override fun setUp() {
        super.setUp()
        disk = EscapingProject(module)
    }

    override fun tearDown() {
        try {
            if (::disk.isInitialized) disk.dispose()
        } finally {
            super.tearDown()
        }
    }

    private fun scopeOf(path: String): CodeScope {
        val file = if (path.isEmpty()) disk.root else disk.file(path)
        return ReadAction.compute<CodeScope, Throwable> { codeScope(project, file, disk.sandbox(project)) }
    }

    private fun <T> onEdt(block: suspend () -> T): T {
        val coroutines = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        var result: Result<T>? = null
        coroutines.launch { result = runCatching { block() } }
        try {
            PlatformTestUtil.waitWithEventsDispatching("Capture should finish", { result != null }, 20)
            return result!!.getOrThrow()
        } finally {
            coroutines.cancel()
        }
    }

    private fun load(
        scope: CodeScope,
        previous: CodeSnapshot? = null,
    ) = onEdt { CodeReviewLoader(project, disk.sandbox(project)).load(scope, previous) }

    private fun assertNoSecrets(snapshot: CodeSnapshot) {
        for (file in snapshot.files) {
            for (secret in EscapingProject.SECRETS) assertFalse("${file.path} holds $secret", file.text.contains(secret))
        }
    }

    fun `test project scope skips symlinks leaving the project and credential files`() {
        val snapshot = load(scopeOf(""))

        assertEquals(listOf("app/A.kt", "app/B.kt"), snapshot.files.map { it.path })
        assertNoSecrets(snapshot)
        assertTrue(snapshot.ignoredCount > 0)
        assertEquals(emptyList<SkippedFile>(), snapshot.skipped)
    }

    fun `test folder scope skips linked files and credentials inside it`() {
        val snapshot = load(scopeOf("app"))

        assertEquals(listOf("app/A.kt", "app/B.kt"), snapshot.files.map { it.path })
        assertNoSecrets(snapshot)
    }

    fun `test a scope cannot start at a symlink out of the project or a credential file`() {
        for (path in listOf("leak-dir", "up", "app/leak.txt")) {
            val error = Assert.assertThrows(IllegalArgumentException::class.java) { scopeOf(path) }
            assertTrue("$path: ${error.message}", error.message.orEmpty().contains("outside the project directory"))
        }
        for (path in listOf(".env", "keys/id_rsa", "app/key-alias.txt", "app/env-alias.txt")) {
            val error = Assert.assertThrows(IllegalArgumentException::class.java) { scopeOf(path) }
            assertTrue("$path: ${error.message}", error.message.orEmpty().contains("credentials"))
        }
    }

    fun `test a stored scope that was turned into a symlink fails instead of reading it`() {
        val scope = scopeOf("app/A.kt")
        val file = disk.file("app/A.kt")
        Files.delete(disk.directory.resolve("app/A.kt"))
        Files.createSymbolicLink(disk.directory.resolve("app/A.kt"), Path.of("../../outside/secret.txt"))

        // The VFS still holds the regular file; the real path on disk decides.
        val result = onEdt { CodeReviewLoader(project, disk.sandbox(project)).loadFile("app/A.kt", file) }
        assertTrue(result is CodeReviewLoader.LoadResult.Skipped)
        val error = Assert.assertThrows(IllegalArgumentException::class.java) { load(scope) }
        assertTrue(error.message.orEmpty().contains("outside the project directory"))
    }

    fun `test loading one file refuses outside and credential files`() {
        val loader = CodeReviewLoader(project, disk.sandbox(project))
        for (path in listOf("app/leak.txt", "leak-dir/secret.txt", "up/outside/secret.txt", ".env", "keys/id_rsa", "app/key-alias.txt")) {
            val result = onEdt { loader.loadFile(path, disk.file(path)) }
            assertTrue(path, result is CodeReviewLoader.LoadResult.Skipped)
        }
        assertTrue(onEdt { loader.loadFile("app/A.kt", disk.file("app/A.kt")) } is CodeReviewLoader.LoadResult.Loaded)
    }

    fun `test deferred text rechecks disk size before the VFS sees a replacement`() {
        val path = "app/A.kt"
        val virtual = disk.file(path)
        val diskPath = disk.directory.resolve(path)
        val limits = CodeLimits(maxFileChars = Files.size(diskPath).toInt())
        val index = CodeFileIndex(disk.directory.resolve("test-index").resolve("code-files.idx"))
        val loader = CodeReviewLoader(project, disk.sandbox(project), fileIndex = index)
        val scope = scopeOf("app")
        onEdt { loader.load(scope, null, limits) }
        val snapshot = onEdt { loader.load(scope, null, limits) }
        val deferred = snapshot.byPath.getValue(path)
        assertTrue(deferred.deferred)
        val modified = virtual.timeStamp
        val original = Files.readString(diskPath)

        // The fingerprint is unchanged after normalization, but the bytes now exceed this review's limit.
        Files.writeString(diskPath, original.replace("\n", "\r\n"))
        assertEquals(limits.maxFileChars.toLong(), virtual.length)
        Assert.assertThrows(IllegalStateException::class.java) { deferred.text }
        assertTrue(deferred.invalidated)
        assertNull(
            index.lookup(virtual.path, modified, deferred.length, deferred.fileTypeName.orEmpty(), limits),
        )

        Files.writeString(diskPath, original)
        val reloaded = onEdt { loader.load(scope, snapshot, limits) }.byPath.getValue(path)
        assertFalse(reloaded.deferred)
        assertEquals(original, reloaded.text)
    }

    fun `test snapshot text survives a rename to a protected path`() {
        val source = disk.file("app/A.kt")
        val manager = FileDocumentManager.getInstance()
        val document = checkNotNull(manager.getDocument(source))
        val original = "// before the rename αβγ\n".repeat(50) + "fun a() = 3\n"
        WriteCommandAction.runWriteCommandAction(project) { document.setText(original) }
        val file = load(scopeOf("app")).byPath.getValue("app/A.kt")
        assertEquals(original, file.text)

        WriteCommandAction.runWriteCommandAction(project) {
            source.rename(this, ".env.kt")
            document.setText("TOKEN=changed\n")
        }
        assertTrue(manager.isDocumentUnsaved(document))
        file.dropText()
        assertEquals("fun a() = 3", file.lines(51..51))
        assertEquals(original, file.text)
    }

    fun `test source lookup for review paths stays inside the project`() {
        val sandbox = disk.sandbox(project)

        fun find(
            path: String,
            absolutePath: String? = null,
        ) = ReadAction.compute<String?, Throwable> { findSourceFile(project, path, absolutePath, sandbox)?.path }

        assertEquals("${disk.root.path}/app/A.kt", find("app/A.kt"))
        assertEquals("${disk.root.path}/app/A.kt", find("whatever", "${disk.root.path}/app/A.kt"))
        for (path in listOf(
            "app/leak.txt",
            "leak-dir/secret.txt",
            "../outside/secret.txt",
            "app/../../outside/secret.txt",
            ".env",
            "keys/id_rsa",
        )) {
            assertNull(path, find(path))
            assertNull("absolute $path", find("x", "${disk.root.path}/$path"))
        }
        assertNull(find("x", "${disk.directory.parent}/outside/secret.txt"))
    }
}
