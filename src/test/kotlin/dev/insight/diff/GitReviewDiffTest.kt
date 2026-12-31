package dev.insight.diff

import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsDirectoryMapping
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.changes.VcsDirtyScopeManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.vcsUtil.VcsUtil
import dev.insight.agent.ProjectSandbox
import dev.insight.diff.git.GitReviewDiffProvider
import git4idea.GitContentRevision
import git4idea.GitRevisionNumber
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Exercises real Git refs, divergent branches and snapshot contents without changing checkout during review. Each test gets a
 * fresh repository, mapped as a content root and Git root of the shared light project; [tearDown] removes both.
 */
class GitReviewDiffTest : BasePlatformTestCase() {
    private lateinit var directory: Path
    private lateinit var root: VirtualFile
    private lateinit var scope: CoroutineScope
    private var previousMappings: List<VcsDirectoryMapping>? = null
    private var contentRoot: VirtualFile? = null
    private lateinit var baseId: String
    private lateinit var topicId: String
    private val request get() = ReviewDiffRequest(ReviewDiffMode.REVISIONS, root.path, "main", "topic")

    override fun setUp() {
        super.setUp()
        assumeTrue("git is not on PATH", gitAvailable())
        scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        directory = Files.createTempDirectory("insight-review-git")
        git("init", "-b", "main")
        git("config", "user.email", "review-test@example.com")
        git("config", "user.name", "Review Test")
        git("config", "commit.gpgsign", "false")
        write("sample.txt", "base\n")
        Files.createDirectories(directory.resolve("nested"))
        CLEAN_PATHS.forEach { write(it, "clean base\n") }
        write(".gitignore", "ignored.txt\n")
        write("old.txt", "rename me\n")
        write("deleted.txt", "delete me\n")
        Files.createDirectories(directory.resolve(".insight/canvas-sessions"))
        write("going-private.txt", "moving out of view\n")
        write(".insight/canvas-sessions/coming-public.txt", "moving into view\n")
        git("add", ".")
        git("commit", "-m", "base")
        baseId = git("rev-parse", "HEAD")
        val unrelatedId = git("commit-tree", git("rev-parse", "$baseId^{tree}"), "-m", "unrelated history")
        git("branch", "unrelated", unrelatedId)
        git("checkout", "-b", "topic")
        write("sample.txt", "topic\n")
        write("added.txt", "new file\n")
        git("mv", "old.txt", "renamed.txt")
        git("mv", "going-private.txt", ".insight/canvas-sessions/now-private.txt")
        git("mv", ".insight/canvas-sessions/coming-public.txt", "now-public.txt")
        git("rm", "deleted.txt")
        git("add", ".")
        git("commit", "-m", "topic")
        topicId = git("rev-parse", "HEAD")
        git("checkout", "main")
        write("main-only.txt", "only on main\n")
        git("add", ".")
        git("commit", "-m", "main diverges")
        write("sample.txt", "working copy\n")
        write("untracked.txt", "untracked disk\n")
        write("ignored.txt", "ignored disk\n")
        git("mv", "old.txt", "renamed-local.txt")
        write("old.txt", "new untracked content\n")
        root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(directory)!!
        root.refresh(false, true)
        PsiTestUtil.addContentRoot(module, root)
        contentRoot = root
        val vcs = ProjectLevelVcsManager.getInstance(project)
        previousMappings = vcs.directoryMappings
        vcs.setDirectoryMappings(listOf(VcsDirectoryMapping(root.path, "Git")))
        // As in the IDE, the review discovers the repository before loading from it.
        onEdt { withContext(Dispatchers.IO) { GitReviewDiffProvider().repositories(project) } }
    }

    override fun tearDown() {
        try {
            if (::scope.isInitialized) scope.cancel()
            previousMappings?.let { ProjectLevelVcsManager.getInstance(project).setDirectoryMappings(it) }
            contentRoot?.let { root ->
                ModuleRootModificationUtil.updateModel(module) { model ->
                    model.contentEntries.firstOrNull { it.file == root }?.let(model::removeContentEntry)
                }
            }
            if (::directory.isInitialized) directory.toFile().deleteRecursively()
            if (previousMappings != null) {
                // The light project is shared with later tests; discard this repository's cached changes.
                VcsDirtyScopeManager.getInstance(project).markEverythingDirty()
                var updated = false
                ChangeListManager.getInstance(project).invokeAfterUpdate(true) { updated = true }
                PlatformTestUtil.waitWithEventsDispatching("Git fixture changes should be cleared", { updated }, 10)
            }
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun `test discovery lists the repository root with its branches`() {
        val repositories = onEdt { withContext(Dispatchers.IO) { GitReviewDiffProvider().repositories(project) } }
        assertTrue(repositories.single { it.path == root.path }.refs.containsAll(listOf("main", "topic")))
    }

    fun `test revisions compare the exact sides of two branches`() {
        val direct = load(request)
        assertEquals("base\n", direct.named("sample.txt").before)
        assertEquals("topic\n", direct.named("sample.txt").after)
        assertEquals("deleted", direct.named("main-only.txt").status)
        assertEquals("added", direct.named("added.txt").status)
        assertEquals("deleted", direct.named("deleted.txt").status)
        assertEquals("renamed", direct.named("renamed.txt").status)
        assertTrue(direct.named("renamed.txt").previousPath!!.endsWith("old.txt"))
        val movedToPrivate = direct.named("going-private.txt")
        assertEquals("deleted", movedToPrivate.status)
        assertEquals("moving out of view\n", movedToPrivate.before)
        assertEquals("", movedToPrivate.after)
        val movedToPublic = direct.named("now-public.txt")
        assertEquals("added", movedToPublic.status)
        assertNull(movedToPublic.previousPath)
        assertEquals("", movedToPublic.before)
        assertEquals("moving into view\n", movedToPublic.after)
        assertFalse(direct.files.any { ".insight/canvas-sessions/" in it.path })
        assertEquals(topicId, direct.comparison.targetRevision)
    }

    fun `test merge base and commit sources compare from the common ancestor`() {
        val branch = load(request.copy(mode = ReviewDiffMode.MERGE_BASE))
        assertEquals(baseId, branch.comparison.baseRevision)
        assertFalse(branch.files.any { it.path.endsWith("main-only.txt") })
        assertEquals("topic\n", branch.named("sample.txt").after)

        val commit = load(request.copy(base = "topic^", target = topicId))
        assertEquals(baseId, commit.comparison.baseRevision)
        assertEquals(branch.files.map { it.fingerprint }, commit.files.map { it.fingerprint })
    }

    fun `test merge base of unrelated refs reports the missing common ancestor`() {
        val error =
            Assert.assertThrows(
                VcsException::class.java,
            ) { load(request.copy(mode = ReviewDiffMode.MERGE_BASE, target = "unrelated")) }
        assertEquals("No common ancestor between main and unrelated", error.message)
    }

    fun `test working tree reads unsaved editor text and untracked files without touching disk`() {
        editAll(CLEAN_PATHS + listOf("untracked.txt", "ignored.txt"), "unsaved edit\n")
        val recreated = root.findFileByRelativePath("old.txt")!!.path
        val working = load(request.copy(mode = ReviewDiffMode.WORKING_TREE, base = "main"), setOf(recreated))
        assertEquals("working copy\n", working.named("sample.txt").after)
        assertEquals("renamed", working.named("renamed-local.txt").status)
        assertEquals(setOf(recreated, "${root.path}/untracked.txt"), working.untracked.map { it.absolutePath }.toSet())
        assertEquals("untracked", working.named("old.txt").status)
        assertEquals("new untracked content\n", working.named("old.txt").after)
        CLEAN_PATHS.forEach { name ->
            assertEquals(name, "clean base\n", working.named(name.substringAfterLast('/')).before)
            assertEquals(name, "unsaved edit\n", working.named(name.substringAfterLast('/')).after)
            assertEquals("clean base\n", Files.readString(directory.resolve(name)))
        }
        assertFalse(working.files.any { it.path.endsWith("/untracked.txt") || it.path.endsWith("/ignored.txt") })
    }

    fun `test refreshes observe editor edits and a ref moving to another commit`() {
        val refreshRequest = request.copy(mode = ReviewDiffMode.WORKING_TREE, base = "review-base")
        git("branch", "-f", "review-base", "main")
        load(refreshRequest)
        editAll(listOf("clean.txt"), "another edit\n")
        assertEquals("another edit\n", load(refreshRequest).named("clean.txt").after)
        git("branch", "-f", "review-base", "topic")
        val moved = load(refreshRequest)
        assertEquals(topicId, moved.comparison.baseRevision)
        assertEquals("topic\n", moved.named("sample.txt").before)
    }

    fun `test unknown refs fail instead of falling back to local changes`() {
        Assert.assertThrows(VcsException::class.java) { load(request.copy(base = "missing-ref")) }
        assertEquals("main", git("symbolic-ref", "--short", "HEAD"))
    }

    fun `test revisionSizes resolves exact blob sizes in a batch including special filenames`() {
        val provider = GitReviewDiffProvider()
        val revision = GitRevisionNumber(baseId)
        val present =
            CLEAN_PATHS.map { rel ->
                rel to GitContentRevision.createRevision(VcsUtil.getFilePath(directory.resolve(rel).toFile(), false), revision, project)
            }
        val missing =
            GitContentRevision.createRevision(
                VcsUtil.getFilePath(directory.resolve("does not exist.txt").toFile(), false),
                revision,
                project,
            )
        val sizes =
            onEdt {
                withContext(Dispatchers.IO) { provider.revisionSizes(project, present.map { it.second } + missing) }
            }
        for ((rel, contentRevision) in present) {
            assertEquals(rel, Files.size(directory.resolve(rel)), sizes[contentRevision])
        }
        assertNull(sizes[missing])
    }

    fun `test commit metadata is populated for merge base, reversed, diverged, and working tree`() {
        val mergeBase = load(ReviewDiffRequest(ReviewDiffMode.MERGE_BASE, root.path, "main", "topic"))
        assertEquals(listOf("topic"), mergeBase.commits.included.map { it.subject })
        assertTrue(mergeBase.commits.reversed.isEmpty())

        val mergeBaseReversed = load(ReviewDiffRequest(ReviewDiffMode.MERGE_BASE, root.path, "HEAD", "HEAD~1"))
        assertTrue(mergeBaseReversed.commits.included.isEmpty())
        assertEquals(listOf("main diverges"), mergeBaseReversed.commits.reversed.map { it.subject })

        val diverged = load(ReviewDiffRequest(ReviewDiffMode.REVISIONS, root.path, "main", "topic"))
        assertEquals(listOf("topic"), diverged.commits.included.map { it.subject })
        assertEquals(listOf("main diverges"), diverged.commits.reversed.map { it.subject })

        val reversed = load(ReviewDiffRequest(ReviewDiffMode.REVISIONS, root.path, "HEAD", "HEAD~1"))
        assertTrue(reversed.commits.included.isEmpty())
        assertEquals(listOf("main diverges"), reversed.commits.reversed.map { it.subject })

        val forward = load(ReviewDiffRequest(ReviewDiffMode.REVISIONS, root.path, "HEAD~1", "HEAD"))
        assertEquals(listOf("main diverges"), forward.commits.included.map { it.subject })
        assertTrue(forward.commits.reversed.isEmpty())

        val workingTree = load(ReviewDiffRequest(ReviewDiffMode.WORKING_TREE, root.path, "HEAD~1"))
        assertEquals(listOf("main diverges"), workingTree.commits.included.map { it.subject })
        assertTrue(workingTree.commits.reversed.isEmpty())
    }

    private fun load(
        request: ReviewDiffRequest,
        untracked: Set<String> = emptySet(),
    ): ReviewSnapshot =
        onEdt {
            withContext(Dispatchers.IO) { DiffReviewLoader(project, ProjectSandbox(project) { root }).load(untracked, request) }
        }

    /** Runs [block] in an EDT coroutine while this thread dispatches events, as the loader expects; rethrows its failure. */
    private fun <T> onEdt(block: suspend CoroutineScope.() -> T): T {
        var result: Result<T>? = null
        scope.launch { result = runCatching { block() } }
        PlatformTestUtil.waitWithEventsDispatching("Git snapshots should load", { result != null }, 30)
        return result!!.getOrThrow()
    }

    private fun editAll(
        paths: List<String>,
        text: String,
    ) = paths
        .map { name ->
            FileDocumentManager.getInstance().getDocument(root.findFileByRelativePath(name)!!)!!
        }.also { documents -> WriteCommandAction.runWriteCommandAction(project) { documents.forEach { it.setText(text) } } }

    private fun ReviewSnapshot.named(name: String) = files.single { it.path.substringAfterLast('/') == name }

    private fun write(
        path: String,
        text: String,
    ) {
        Files.writeString(directory.resolve(path), text)
    }

    private fun git(vararg args: String): String {
        val outputFile = Files.createTempFile("insight-review-git-output", ".log")
        try {
            val process =
                ProcessBuilder(listOf("git", "-C", directory.toString()) + args)
                    .redirectErrorStream(true)
                    .redirectOutput(outputFile.toFile())
                    .start()
            try {
                assertTrue("git ${args.joinToString(" ")} timed out", process.waitFor(10, TimeUnit.SECONDS))
                val output = Files.readString(outputFile)
                assertEquals(output, 0, process.exitValue())
                return output.trim()
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        } finally {
            Files.deleteIfExists(outputFile)
        }
    }

    private companion object {
        val CLEAN_PATHS =
            listOf("clean.txt", "with space.txt", " leading.txt", "[draft].txt", ":notes.txt", "café.txt", "nested/nested-clean.txt")

        fun gitAvailable(): Boolean =
            try {
                val process =
                    ProcessBuilder(
                        "git",
                        "--version",
                    ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0
            } catch (_: java.io.IOException) {
                false
            }
    }
}
