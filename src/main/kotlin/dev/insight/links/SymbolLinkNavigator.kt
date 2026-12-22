package dev.insight.links

import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativePoint
import dev.insight.ui.labelListCellRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.swing.JList

/**
 * Follows a symbol link from any view: looks up the mention's declarations, opens the only one, or lists several the way
 * Find Usages does, most likely first. Views decide what opening means through [open] and how a miss is reported through
 * [notice]; by default a declaration opens in the editor. [preferred] may pick one of several declarations without asking,
 * such as one the view already shows. With [openFile], several declarations are listed one entry per file instead, and the
 * chosen file's declarations are handed over together, for views that list them on the file they open.
 */
object SymbolLinkNavigator {
    private val LOG = logger<SymbolLinkNavigator>()

    fun follow(
        project: Project,
        scope: CoroutineScope,
        mention: SymbolMention,
        hints: SymbolHints,
        at: () -> RelativePoint,
        notice: (String) -> Unit,
        relativePath: (SymbolCandidate) -> String = { it.path },
        preferred: (List<SymbolCandidate>) -> SymbolCandidate? = { null },
        open: (SymbolCandidate) -> Unit = { openDeclaration(project, it, scope) },
        openFile: ((SymbolCandidateFile) -> Unit)? = null,
    ) {
        scope.launch(Dispatchers.EDT) {
            try {
                val found = ProjectSymbols.find(project, mention.name).map { it.copy(path = relativePath(it)) }
                if (project.isDisposed) return@launch
                followRanked(
                    mention.name,
                    rankSymbolCandidates(found, mention, hints),
                    notice,
                    preferred,
                    open,
                    openFile,
                    askSymbol = { choose(mention.name, it, at(), open) },
                    askFile = { files, onChosen -> chooseFile(mention.name, files, at(), onChosen) },
                )
            } catch (e: Throwable) {
                if (e is CancellationException || e is ControlFlowException) throw e
                LOG.warn("Unable to find declarations of ${mention.name}", e)
                notice("Unable to find declarations of ${mention.name}: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /**
     * Decides what following a link to [name] does with its [ranked] declarations: report a miss, open the only or
     * [preferred] one, or ask the user with [askSymbol], or with [askFile] when [openFile] takes one entry per file.
     */
    internal fun followRanked(
        name: String,
        ranked: List<SymbolCandidate>,
        notice: (String) -> Unit,
        preferred: (List<SymbolCandidate>) -> SymbolCandidate?,
        open: (SymbolCandidate) -> Unit,
        openFile: ((SymbolCandidateFile) -> Unit)?,
        askSymbol: (List<SymbolCandidate>) -> Unit,
        askFile: (List<SymbolCandidateFile>, (SymbolCandidateFile) -> Unit) -> Unit,
    ) {
        when (ranked.size) {
            0 -> notice("No declaration of $name found in project sources")
            1 -> open(ranked.single())
            else -> {
                val picked = preferred(ranked)
                when {
                    openFile == null -> picked?.let(open) ?: askSymbol(ranked)
                    picked != null -> openFile(symbolCandidateFileFor(ranked, picked))
                    else -> {
                        val files = symbolCandidateFiles(ranked)
                        if (files.size == 1) openFile(files.single()) else askFile(files, openFile)
                    }
                }
            }
        }
    }

    /** Lists [candidates] in a popup at [point] and passes the chosen one to [onChosen]. */
    fun choose(
        name: String,
        candidates: List<SymbolCandidate>,
        point: RelativePoint,
        onChosen: (SymbolCandidate) -> Unit,
    ) {
        JBPopupFactory
            .getInstance()
            .createPopupChooserBuilder(candidates)
            .setTitle(symbolCandidatesTitle(name, candidates.size))
            .setRenderer(CandidateRenderer())
            .setNamerForFiltering { "${it.container.orEmpty()} ${it.name} ${it.path}" }
            .setItemChosenCallback(onChosen)
            .createPopup()
            .show(point)
    }

    /** Lists one entry per file of [files] in a popup at [point] and passes the chosen file to [onChosen]. */
    fun chooseFile(
        name: String,
        files: List<SymbolCandidateFile>,
        point: RelativePoint,
        onChosen: (SymbolCandidateFile) -> Unit,
    ) {
        JBPopupFactory
            .getInstance()
            .createPopupChooserBuilder(files)
            .setTitle(symbolCandidateFilesTitle(name, files.size))
            .setRenderer(labelListCellRenderer { file: SymbolCandidateFile -> symbolCandidateFileLabel(file) })
            .setNamerForFiltering { it.path }
            .setItemChosenCallback(onChosen)
            .createPopup()
            .show(point)
    }

    fun openDeclaration(
        project: Project,
        candidate: SymbolCandidate,
        scope: CoroutineScope? = null,
    ) {
        val path = candidate.absolutePath.replace('\\', '/')
        val cached = LocalFileSystem.getInstance().findFileByPath(path)?.takeIf { it.isValid }
        if (cached != null) {
            OpenFileDescriptor(
                project,
                cached,
                (candidate.line - 1).coerceAtLeast(0),
                (candidate.column - 1).coerceAtLeast(0),
            ).navigate(true)
            return
        }
        scope?.launch(Dispatchers.EDT) {
            try {
                val refreshed =
                    withContext(Dispatchers.IO) {
                        LocalFileSystem.getInstance().refreshAndFindFileByPath(path)
                    }?.takeIf { it.isValid }
                if (!project.isDisposed && refreshed != null) {
                    OpenFileDescriptor(
                        project,
                        refreshed,
                        (candidate.line - 1).coerceAtLeast(0),
                        (candidate.column - 1).coerceAtLeast(0),
                    ).navigate(true)
                }
            } catch (e: Throwable) {
                if (e is CancellationException || e is ControlFlowException) throw e
                LOG.warn("Unable to open declaration at ${candidate.path}", e)
            }
        }
    }

    private class CandidateRenderer : ColoredListCellRenderer<SymbolCandidate>() {
        override fun customizeCellRenderer(
            list: JList<out SymbolCandidate>,
            value: SymbolCandidate,
            index: Int,
            selected: Boolean,
            hasFocus: Boolean,
        ) {
            append(value.name)
            append("  " + symbolCandidateDetail(value), SimpleTextAttributes.GRAYED_ATTRIBUTES)
            append("  " + symbolCandidateLocation(value), SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
        }
    }
}
