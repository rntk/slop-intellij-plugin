package dev.insight.codereview

import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.util.PsiTreeUtil
import dev.insight.agent.findSourceFile
import dev.insight.callgraph.CallGraphLanguageSupport
import dev.insight.callgraph.ProjectGraphAnalyzer
import dev.insight.callgraph.callGraphSupports
import dev.insight.graph.RelationKind
import dev.insight.model.CodeFile
import kotlinx.coroutines.CancellationException

private val LOG = logger<DeepTopicImport>()

/**
 * The imports of [file], each resolved to the project declaration it names when the project file holds the captured
 * text and indexes are ready. Call in a read action.
 */
internal fun scanDeepTopicImports(
    project: Project,
    file: CodeFile,
    type: FileType,
    text: String = file.text,
): List<DeepTopicImport> {
    val physical =
        findSourceFile(project, file.path, file.absolutePath)
            ?.let { PsiManager.getInstance(project).findFile(it) }
            ?.takeIf { it.textLength == text.length && it.text == text }
    val psi =
        physical ?: (type as? LanguageFileType)?.let {
            PsiFileFactory.getInstance(project).createFileFromText(file.path.substringAfterLast('/'), type, text)
        } ?: return emptyList()
    val supports = psi.callGraphSupports()
    if (supports.isEmpty()) return emptyList()

    fun isImport(element: PsiElement) = supports.any { it.relationKind(element) == RelationKind.IMPORT }
    val all = PsiTreeUtil.collectElements(psi) { isImport(it) }.toList()
    if (all.isEmpty()) return emptyList()
    // Grouped imports such as Go's import block hold one spec per imported package.
    val statements = all.filter { element -> all.none { it !== element && PsiTreeUtil.isAncestor(it, element, true) } }
    val leaves = all.filter { element -> all.none { it !== element && PsiTreeUtil.isAncestor(element, it, true) } }
    val lines = LineStarts(text)
    val targets =
        if (physical != null &&
            !DumbService.isDumb(project)
        ) {
            resolveImports(project, physical, statements, leaves)
        } else {
            emptyMap()
        }
    return leaves.map { leaf ->
        val statement = statements.first { it === leaf || PsiTreeUtil.isAncestor(it, leaf, true) }

        fun linesOf(range: TextRange) = lines.line(range.startOffset)..lines.line(maxOf(range.startOffset, range.endOffset - 1))
        DeepTopicImport(
            path = deepTopicImportPath(leaf.text),
            lines = linesOf(leaf.textRange),
            target = targets[leaf],
            statement = linesOf(statement.textRange),
        )
    }
}

/** The project declaration each of [leaves] imports, found with the call graph's reference resolution. */
private fun resolveImports(
    project: Project,
    file: PsiFile,
    statements: List<PsiElement>,
    leaves: List<PsiElement>,
): Map<PsiElement, DeepTopicImportTarget> {
    val range = TextRange(statements.minOf { it.textRange.startOffset }, statements.maxOf { it.textRange.endOffset })
    val index = ProjectFileIndex.getInstance(project)
    val found = HashMap<PsiElement, DeepTopicImportTarget>()
    try {
        ProjectGraphAnalyzer.relationsWithSites(file, lineRange = range, inferredOnly = true) { _, target, kind, site ->
            if (kind != RelationKind.IMPORT) return@relationsWithSites
            ProgressManager.checkCanceled()
            val offset = site.textRange.startOffset
            val leaf = leaves.firstOrNull { it.textRange.containsOffset(offset) } ?: return@relationsWithSites
            if (leaf in found) return@relationsWithSites
            val virtualFile = target.containingFile?.virtualFile ?: return@relationsWithSites
            if (!virtualFile.isInLocalFileSystem ||
                !index.isInContent(virtualFile) ||
                index.isInLibrary(virtualFile)
            ) {
                return@relationsWithSites
            }
            found[leaf] = DeepTopicImportTarget(virtualFile.path, outlineName(target))
        }
    } catch (e: Throwable) {
        if (e is ControlFlowException || e is CancellationException) throw e
        LOG.info("Could not resolve the imports of ${file.name}: ${e.message}")
    }
    return found
}

/** [target]'s name qualified by its enclosing declarations, as the outline names atoms; empty for a file or package. */
private fun outlineName(target: PsiElement): String {
    if (target is PsiFile) return ""
    val supports = CallGraphLanguageSupport.EP_NAME.extensionList
    return generateSequence(target) { it.parent }
        .takeWhile { it !is PsiFile }
        .filter { element -> element is PsiNamedElement && supports.any { it.symbolKind(element) != null } }
        .mapNotNull { (it as PsiNamedElement).name?.takeIf(String::isNotBlank) }
        .toList()
        .asReversed()
        .joinToString(".")
}

/** 1-based line numbers of offsets in [text]. */
internal class LineStarts(
    text: String,
) {
    private val starts =
        buildList {
            add(0)
            text.forEachIndexed { index, c -> if (c == '\n') add(index + 1) }
        }.toIntArray()

    fun line(offset: Int): Int {
        val found = starts.binarySearch(offset)
        return if (found >= 0) found + 1 else -found - 1
    }
}
