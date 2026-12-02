package dev.insight.core

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile

/** Opens this location in a text editor, moving the caret there; null when the file has no text editor. EDT only. */
fun OpenFileDescriptor.openInTextEditor(focus: Boolean): Editor? =
    FileEditorManager.getInstance(project).openTextEditor(this, focus)

/** Opens this location and returns the editors now showing its file, of any kind. EDT only. */
fun OpenFileDescriptor.openedEditors(focus: Boolean): List<FileEditor> =
    FileEditorManager.getInstance(project).openEditor(this, focus)

/** Opens this file in its editors (text or custom) without a caret position and returns them. EDT only. */
fun VirtualFile.openInEditor(project: Project, focus: Boolean = true): List<FileEditor> =
    OpenFileDescriptor(project, this).openedEditors(focus)
