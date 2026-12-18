package dev.insight.diff

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsDirectoryMapping
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ContentRevision
import com.intellij.openapi.vcs.changes.CurrentContentRevision
import com.intellij.openapi.vcs.history.VcsRevisionNumber
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.vcsUtil.VcsUtil
import dev.insight.agent.EscapingProject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Diff review capture withholds changed files outside the project directory, behind symlinks, or naming credentials. */
class DiffReviewSandboxTest : BasePlatformTestCase() {
    private lateinit var disk: EscapingProject
    private var previousMappings: List<VcsDirectoryMapping>? = null

    override fun setUp() {
        super.setUp()
        disk = EscapingProject(module)
    }

    override fun tearDown() {
        try {
            previousMappings?.let { ProjectLevelVcsManager.getInstance(project).setDirectoryMappings(it) }
            if (::disk.isInitialized) disk.dispose()
        } finally {
            super.tearDown()
        }
    }

    private fun absolute(relative: String) = "${disk.root.path}/$relative"

    private fun path(relative: String): FilePath = VcsUtil.getFilePath(disk.directory.resolve(relative).toFile(), false)

    private fun stored(
        text: String,
        file: FilePath,
    ) = object : ContentRevision {
        override fun getFile() = file

        override fun getRevisionNumber() = VcsRevisionNumber.Int(1)

        override fun getContent() = text
    }

    /** A change whose after side is the file on disk, as in the working tree, and whose before side is committed text. */
    private fun working(relative: String) = Change(stored("old-$relative\n", path(relative)), CurrentContentRevision(path(relative)))

    private fun provide(
        changes: List<Change>,
        untracked: List<FilePath> = emptyList(),
    ) = ExtensionTestUtil.maskExtensions(
        ReviewDiffProvider.EP_NAME,
        listOf(
            object : ReviewDiffProvider {
                override suspend fun repositories(project: Project) = emptyList<ReviewRepository>()

                override fun changes(
                    project: Project,
                    request: ReviewDiffRequest,
                ) = ReviewChanges(changes, ReviewComparison(request, "base", null), untracked)
            },
        ),
        testRootDisposable,
    )

    private fun load(
        mode: ReviewDiffMode,
        includedUntracked: Set<String> = emptySet(),
    ): ReviewSnapshot {
        val coroutines = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        var result: Result<ReviewSnapshot>? = null
        coroutines.launch {
            result =
                runCatching {
                    withContext(Dispatchers.IO) {
                        DiffReviewLoader(
                            project,
                            disk.sandbox(project),
                        ).load(includedUntracked, ReviewDiffRequest(mode, disk.root.path, "main", "topic"))
                    }
                }
        }
        try {
            PlatformTestUtil.waitWithEventsDispatching("Diff capture should finish", { result != null }, 20)
            return result!!.getOrThrow()
        } finally {
            coroutines.cancel()
        }
    }

    private fun assertNoSecrets(snapshot: ReviewSnapshot) {
        for (file in snapshot.files) {
            val text = listOfNotNull(file.before, file.after, file.patch).joinToString("\n")
            for (secret in EscapingProject.SECRETS + "old-.env" + "old-keys") assertFalse("${file.path}: $secret", text.contains(secret))
        }
    }

    fun `test working tree changes through symlinks and credential files are left out`() {
        val unsafe =
            listOf(
                "app/leak.txt",
                "leak-dir/secret.txt",
                "up/outside/secret.txt",
                ".env",
                "keys/id_rsa",
                "app/key-alias.txt",
                "app/env-alias.txt",
            )
        provide(unsafe.map(::working) + working("app/A.kt"))

        val snapshot = load(ReviewDiffMode.WORKING_TREE)

        assertEquals(listOf(absolute("app/A.kt")), snapshot.files.map { it.absolutePath })
        assertEquals("fun a() = 1\n", snapshot.files.single().after)
        assertNoSecrets(snapshot)
    }

    fun `test committed changes to credential files and outside paths are left out`() {
        fun committed(relative: String) = Change(stored("old-$relative\n", path(relative)), stored("new-$relative\n", path(relative)))
        provide(listOf(committed(".env"), committed("keys/id_rsa"), committed("../outside/secret.txt"), committed("app/A.kt")))

        val snapshot = load(ReviewDiffMode.REVISIONS)

        assertEquals(listOf(absolute("app/A.kt")), snapshot.files.map { it.absolutePath })
        assertNoSecrets(snapshot)
    }

    fun `test a committed symlink stays its link text`() {
        // Git objects store a symlink as its target path, so a historical after side holds no outside content.
        provide(listOf(Change(null, stored("../../outside/secret.txt", path("app/link-to-secret.txt")))))

        val snapshot = load(ReviewDiffMode.REVISIONS)

        assertEquals("../../outside/secret.txt", snapshot.files.single().after)
    }

    fun `test untracked symlinks and credential files are neither listed nor read`() {
        val vcs = ProjectLevelVcsManager.getInstance(project)
        previousMappings = vcs.directoryMappings
        vcs.setDirectoryMappings(listOf(VcsDirectoryMapping(disk.root.path, "Git")))
        val untracked = listOf("app/leak.txt", "leak-dir/secret.txt", ".env", "keys/id_rsa", "app/B.kt").map(::path)
        provide(emptyList(), untracked)

        val snapshot = load(ReviewDiffMode.WORKING_TREE, untracked.map { it.path }.toSet())

        assertEquals(listOf(absolute("app/B.kt")), snapshot.untracked.map { it.absolutePath })
        assertEquals(listOf(absolute("app/B.kt")), snapshot.files.map { it.absolutePath })
        assertNoSecrets(snapshot)
    }
}
