package dev.insight.codereview

import dev.insight.model.CodeExclusions
import dev.insight.model.CodeFile
import dev.insight.model.CodeScope
import dev.insight.model.SkippedFile
import java.util.Locale
import javax.swing.tree.DefaultMutableTreeNode

/** A folder of the file tree: [path] is project-relative. */
internal data class FolderEntry(
    val name: String,
    val path: String,
    val loadedFiles: Int = 0,
    val listedFiles: Int = 0,
) {
    override fun toString() = name
}

/** A file listed in scope before the review loads its contents: [path] is project-relative. */
internal data class ScopeFileEntry(
    val path: String,
) {
    val name: String get() = path.substringAfterLast('/')

    override fun toString() = name
}

private class TreeFolder(
    val name: String,
    val path: String,
) {
    val folders = HashMap<String, TreeFolder>()
    val files = mutableListOf<Any>()
    var loadedCount = 0
    var listedCount = 0

    fun toNode(): DefaultMutableTreeNode {
        val node = DefaultMutableTreeNode(FolderEntry(name, path, loadedCount, listedCount))
        folders.values
            .sortedBy { it.name }
            .forEach { node.add(it.toNode()) }
        files
            .sortedBy { it.toString() }
            .forEach { node.add(DefaultMutableTreeNode(it)) }
        return node
    }
}

private enum class EntryKind { LOADED, LISTED }

private fun buildTreeRoot(
    base: String,
    populate: (insert: (path: String, entry: Any, kind: EntryKind) -> Unit) -> Unit,
): DefaultMutableTreeNode {
    val root = TreeFolder("Files", "")
    val basePrefix = if (base.isNotEmpty()) "$base/" else ""

    fun insert(
        path: String,
        entry: Any,
        kind: EntryKind,
    ) {
        val inBase = basePrefix.isNotEmpty() && path.startsWith(basePrefix)
        val relative = if (inBase) path.substring(basePrefix.length) else path
        val prefix = if (inBase) basePrefix else ""
        var current = root
        when (kind) {
            EntryKind.LOADED -> current.loadedCount++
            EntryKind.LISTED -> current.listedCount++
        }
        var start = 0
        while (true) {
            val slash = relative.indexOf('/', start)
            if (slash < 0) break
            val name = relative.substring(start, slash)
            val folderPath = prefix + relative.substring(0, slash)
            current = current.folders.getOrPut(name) { TreeFolder(name, folderPath) }
            when (kind) {
                EntryKind.LOADED -> current.loadedCount++
                EntryKind.LISTED -> current.listedCount++
            }
            start = slash + 1
        }
        current.files += entry
    }

    populate(::insert)
    val rootNode = DefaultMutableTreeNode("Files")
    root.folders.values
        .sortedBy { it.name }
        .forEach { rootNode.add(it.toNode()) }
    root.files
        .sortedBy { it.toString() }
        .forEach { rootNode.add(DefaultMutableTreeNode(it)) }
    return rootNode
}

/**
 * The file tree of [files] below the [base] scope folder, which is the invisible root; paths outside it keep
 * their full folders. Folders come before files in each folder, both in name order.
 */
internal fun buildCodeFileTree(
    files: List<CodeFile>,
    base: String,
): DefaultMutableTreeNode =
    buildTreeRoot(base) { insert ->
        for (file in files) {
            insert(file.path, file, EntryKind.LOADED)
        }
    }

/**
 * The file tree of listed [paths] below the [base] scope folder, before file contents are read. Folders come before files
 * in each folder, both in name order.
 */
internal fun buildScopeListingTree(
    paths: List<String>,
    base: String,
): DefaultMutableTreeNode =
    buildTreeRoot(base) { insert ->
        for (path in paths) {
            insert(path, ScopeFileEntry(path), EntryKind.LISTED)
        }
    }

/** The paths of the files below [root], loaded or only listed, sorted. */
internal fun listedPaths(root: DefaultMutableTreeNode): List<String> =
    root
        .depthFirstEnumeration()
        .toList()
        .mapNotNull {
            when (val entry = (it as DefaultMutableTreeNode).userObject) {
                is CodeFile -> entry.path
                is ScopeFileEntry -> entry.path
                else -> null
            }
        }.sorted()

/** Every loaded file at or beneath [nodes], once each, skipping folders that have no loaded files. */
internal fun loadedPathsBeneath(nodes: List<DefaultMutableTreeNode>): List<String> {
    val result = LinkedHashSet<String>()

    fun collect(node: DefaultMutableTreeNode) {
        when (val entry = node.userObject) {
            is CodeFile -> result += entry.path
            is FolderEntry -> {
                if (entry.loadedFiles == 0) return
                for (i in 0 until node.childCount) {
                    collect(node.getChildAt(i) as DefaultMutableTreeNode)
                }
            }
        }
    }
    nodes.forEach(::collect)
    return result.toList()
}

/** The paths of the loaded files and of the folders with loaded files among the tree [entries]. */
internal fun loadedEntryPaths(entries: List<Any?>): List<String> =
    entries
        .mapNotNull { entry ->
            when (entry) {
                is CodeFile -> entry.path
                is FolderEntry -> entry.path.takeIf { entry.loadedFiles > 0 }
                else -> null
            }
        }.distinct()

/** Patterns for exactly the files and folders of the tree [entries]; the entry file of [scope] is never excluded from it. */
internal fun exclusionPatterns(
    entries: List<Any?>,
    scope: CodeScope?,
): List<String> {
    fun file(path: String) =
        path.takeUnless { scope?.entry == true && it == scope.path }?.let { CodeExclusions.exact(it, directory = false) }
    return entries
        .mapNotNull { entry ->
            when (entry) {
                is CodeFile -> file(entry.path)
                is ScopeFileEntry -> file(entry.path)
                is FolderEntry -> CodeExclusions.exact(entry.path, directory = true)
                else -> null
            }
        }.distinct()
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
