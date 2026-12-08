package dev.insight.codereview

import java.util.Locale
import javax.swing.tree.DefaultMutableTreeNode

/** A folder of the file tree: [path] is project-relative. */
internal data class FolderEntry(
    val name: String,
    val path: String,
) {
    override fun toString() = name
}

/**
 * The file tree of [files] below the [base] scope folder, which is the invisible root; paths outside it keep their full folders.
 * Folders come before files in each folder, both in name order.
 */
internal fun buildCodeFileTree(
    files: List<CodeFile>,
    base: String,
): DefaultMutableTreeNode {
    val root = DefaultMutableTreeNode("Files")
    val folders = HashMap<String, DefaultMutableTreeNode>()
    folders[""] = root
    val fileNodes = mutableListOf<Pair<DefaultMutableTreeNode, DefaultMutableTreeNode>>()
    for (file in files) {
        // Paths below the scope folder; the folder itself is the invisible root.
        val inBase = base.isNotEmpty() && file.path.startsWith("$base/")
        val relative = if (inBase) file.path.removePrefix("$base/") else file.path
        val prefix = if (inBase) "$base/" else ""
        var parent = root
        var folder = ""
        for (name in relative.split('/').dropLast(1)) {
            folder = if (folder.isEmpty()) name else "$folder/$name"
            val owner = parent
            parent =
                folders.getOrPut(folder) { DefaultMutableTreeNode(FolderEntry(name, prefix + folder)).also { fileNodes += owner to it } }
        }
        fileNodes += parent to DefaultMutableTreeNode(file)
    }
    val children = fileNodes.groupBy({ it.first }, { it.second })
    for ((parent, nodes) in children) {
        nodes
            .sortedWith(compareBy<DefaultMutableTreeNode> { it.userObject is CodeFile }.thenBy { it.userObject.toString() })
            .forEach(parent::add)
    }
    return root
}

/** Whether a file event at [path] can concern the review of project [root]: under it, and not in the IDE's `.idea` folder. */
internal fun isReviewablePath(
    root: String,
    path: String,
): Boolean {
    if (path != root && !path.startsWith("$root/")) return false
    return "/.idea/" !in "${path.removePrefix(root)}/"
}

/** [path] below [root] as the scope's exclusions see it: relative to the project, led by the scope folder [scopePath]. */
internal fun scopeRelativePath(
    scopePath: String,
    root: String,
    path: String,
): String = listOf(scopePath, path.removePrefix(root).trim('/')).filter { it.isNotEmpty() }.joinToString("/")

/** The entries of the skipped files list: at most [limit] files with their reason, then how many more of [total] there are. */
internal fun skippedListing(
    skipped: List<SkippedFile>,
    total: Int,
    limit: Int,
): List<String> {
    val listed = skipped.take(limit).map { "${it.path} — ${it.reason.label}" }
    return if (total > listed.size) listed + "… ${total - listed.size} more" else listed
}

internal fun skippedToggleText(total: Int) = "Skipped · ${String.format(Locale.US, "%,d", total)}"
