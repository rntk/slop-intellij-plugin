package dev.insight.canvas

import com.intellij.openapi.vfs.VirtualFile

internal data class CanvasSearchMatch(
    val file: VirtualFile,
    val path: String,
    val line: Int? = null,
    val column: Int? = null,
    val preview: String = "",
)
