package dev.insight.core

import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VirtualFile

/** The project directory, then the content roots: project-relative paths are relative to the first root holding a file. */
internal fun codeScopeRoots(project: Project): List<VirtualFile> =
    (listOfNotNull(project.guessProjectDir()) + ProjectRootManager.getInstance(project).contentRoots).distinct()
