package dev.insight.diff

import dev.insight.model.ReviewFile
import javax.swing.tree.DefaultMutableTreeNode

/** The changed [files] as a tree of folder-name nodes holding file nodes, and the nodes of the files whose paths are in [selection]. */
internal fun buildDiffFileTree(
    files: List<ReviewFile>,
    selection: Set<String>,
): Pair<DefaultMutableTreeNode, List<DefaultMutableTreeNode>> {
    val root = DefaultMutableTreeNode("Changes")
    val folders = mutableMapOf("" to root)
    val selected = mutableListOf<DefaultMutableTreeNode>()
    for (file in files) {
        var parent = root
        var prefix = ""
        for (folder in file.path.split('/').dropLast(1)) {
            prefix += "$folder/"
            val owner = parent
            parent = folders.getOrPut(prefix) { DefaultMutableTreeNode(folder).also(owner::add) }
        }
        val node = DefaultMutableTreeNode(file)
        parent.add(node)
        if (file.path in selection) selected += node
    }
    return root to selected
}

/** Whether [candidate] is the same change as [file]: the same path with the same content. */
internal fun isSameChange(
    candidate: ReviewFile,
    file: ReviewFile,
): Boolean = candidate.path == file.path && candidate.contentFingerprint == file.contentFingerprint

/** The path and content of each of [files], to compare whole changes regardless of order. */
internal fun changeIdentity(files: List<ReviewFile>): Set<Pair<String, String>> =
    files.mapTo(HashSet()) { it.path to it.contentFingerprint }

/** Whether [files], when not empty, are exactly the change [target] names. */
internal fun coversChange(
    files: List<ReviewFile>,
    target: Set<Pair<String, String>>,
): Boolean = files.isNotEmpty() && changeIdentity(files) == target

/** The status after opening changes on a canvas: [shown] files have cards, [pending] wait to be loaded, [unavailable] were left out. */
internal fun diffCanvasOpenedText(
    shown: Int,
    pending: Int,
    unavailable: Int,
): String {
    val opened =
        if (pending > 0) {
            "Opened $shown of ${shown + pending} related changed files on canvas (load more on the canvas)"
        } else {
            "Opened $shown related changed files on canvas"
        }
    val skipped =
        if (unavailable == 0) {
            ""
        } else {
            " · $unavailable files could not be analyzed (missing, unsupported, or different from the reviewed source)"
        }
    return opened + skipped
}
