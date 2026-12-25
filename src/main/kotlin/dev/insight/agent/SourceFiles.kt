package dev.insight.agent

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import dev.insight.core.codeScopeRoots

/**
 * The file of a code review path: on disk, or under a project root (tests use an in-memory file system). Only files the
 * [sandbox] allows are found: under the project directory, also by real path, and not credentials or tool metadata.
 */
internal fun findSourceFile(
    project: Project,
    path: String,
    absolutePath: String?,
    sandbox: ProjectSandbox = ProjectSandbox(project),
): VirtualFile? {
    val denial = sandbox.locationDenials(fresh = true)

    fun VirtualFile?.permitted() = this?.takeIf { it.isValid && !it.isDirectory && denial(it) == null }
    absolutePath?.let { LocalFileSystem.getInstance().findFileByPath(it) }.permitted()?.let { return it }
    val relative = path.replace('\\', '/')
    if (relative.split('/').any { it == ".." }) return null
    return codeScopeRoots(project).firstNotNullOfOrNull { it.findFileByRelativePath(relative).permitted() }
}

/** The local file at [absolutePath] when the [sandbox] allows it; see [findSourceFile]. */
internal fun findPermittedFile(
    project: Project,
    absolutePath: String,
    sandbox: ProjectSandbox = ProjectSandbox(project),
): VirtualFile? =
    LocalFileSystem
        .getInstance()
        .findFileByPath(absolutePath)
        ?.takeIf { it.isValid && sandbox.locationDenial(it) == null }
