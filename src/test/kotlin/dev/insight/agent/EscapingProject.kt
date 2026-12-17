package dev.insight.agent

import com.intellij.openapi.module.Module
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.PsiTestUtil
import java.nio.file.Files
import java.nio.file.Path

/**
 * An on-disk project directory that a malicious repository could ship: symlinks to a file, a directory, and the parent
 * directory outside it, and credential files, inside and behind in-project symlinks. [dispose] removes it again.
 */
internal class EscapingProject(
    private val module: Module,
) {
    private val base: Path = Files.createTempDirectory("insight-capture")
    val directory: Path = Files.createDirectories(base.resolve("project"))
    val root: VirtualFile

    init {
        val outside = Files.createDirectories(base.resolve("outside"))
        Files.writeString(outside.resolve("secret.txt"), OUTSIDE_SECRET)
        Files.createDirectories(directory.resolve("app"))
        Files.writeString(directory.resolve("app/A.kt"), "fun a() = 1\n")
        Files.writeString(directory.resolve("app/B.kt"), "fun b() = 2\n")
        Files.writeString(directory.resolve(".env"), "TOKEN=$ENV_SECRET\n")
        Files.createDirectories(directory.resolve("keys"))
        Files.writeString(directory.resolve("keys/id_rsa"), KEY_SECRET)
        Files.createSymbolicLink(directory.resolve("app/leak.txt"), Path.of("../../outside/secret.txt"))
        Files.createSymbolicLink(directory.resolve("leak-dir"), Path.of("../outside"))
        Files.createSymbolicLink(directory.resolve("up"), Path.of(".."))
        Files.createSymbolicLink(directory.resolve("app/key-alias.txt"), Path.of("../keys/id_rsa"))
        Files.createSymbolicLink(directory.resolve("app/env-alias.txt"), Path.of("../.env"))
        root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(directory)!!
        root.refresh(false, true)
        PsiTestUtil.addContentRoot(module, root)
    }

    /** A sandbox whose project directory is [root], as `guessProjectDir` would be for a real project. */
    fun sandbox(project: com.intellij.openapi.project.Project) = ProjectSandbox(project) { root }

    /** The virtual file at the project-relative [path], without following a final symlink. */
    fun file(path: String): VirtualFile {
        val found = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(directory.resolve(path))
        return checkNotNull(found) { "$path is not on disk" }
    }

    fun dispose() {
        ModuleRootModificationUtil.updateModel(module) { model ->
            model.contentEntries.firstOrNull { it.file == root }?.let(model::removeContentEntry)
        }
        base.toFile().deleteRecursively()
    }

    companion object {
        const val OUTSIDE_SECRET = "outside-secret-content"
        const val ENV_SECRET = "env-secret-content"
        const val KEY_SECRET = "key-secret-content"
        val SECRETS = listOf(OUTSIDE_SECRET, ENV_SECRET, KEY_SECRET)
    }
}
