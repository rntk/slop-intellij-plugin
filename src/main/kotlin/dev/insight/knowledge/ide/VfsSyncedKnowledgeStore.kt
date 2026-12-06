package dev.insight.knowledge.ide

import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import dev.insight.knowledge.FileKnowledgeStore
import dev.insight.knowledge.KnowledgeStore
import dev.insight.knowledge.LedgerEntry

/**
 * A [FileKnowledgeStore] whose writes are announced to the VFS: after each append the ledger file is refreshed
 * asynchronously, so an open editor, the VCS views and project-wide listeners see the new entries without waiting for
 * the next external-change scan. Reads go straight to the file.
 */
class VfsSyncedKnowledgeStore(
    private val delegate: FileKnowledgeStore,
) : KnowledgeStore {
    val file get() = delegate.file

    override fun load(): List<LedgerEntry> = delegate.load()

    override fun loadReadOnly(): List<LedgerEntry> = delegate.loadReadOnly()

    override fun append(entry: LedgerEntry) {
        delegate.append(entry)
        refresh()
    }

    override fun appendIfUnchanged(
        expected: List<LedgerEntry>,
        entry: LedgerEntry,
    ): Boolean = delegate.appendIfUnchanged(expected, entry).also { if (it) refresh() }

    private fun refresh() {
        val files = LocalFileSystem.getInstance()
        val known = files.findFileByNioFile(delegate.file)
        if (known != null) {
            VfsUtil.markDirtyAndRefresh(true, false, false, known)
        } else {
            // The first entry created the file (and maybe its directories): rescan the children of the nearest known
            // ancestor only, never its whole subtree, which may be the project directory.
            val ancestor = generateSequence(delegate.file.parent) { it.parent }.firstNotNullOfOrNull(files::findFileByNioFile)
            if (ancestor != null) VfsUtil.markDirtyAndRefresh(true, false, true, ancestor)
        }
    }
}
