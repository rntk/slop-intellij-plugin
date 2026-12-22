package dev.insight.review.atoms

import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import dev.insight.codereview.CodeFile
import dev.insight.codereview.codeStructure
import dev.insight.review.OUTLINE_CONTAINER_KINDS
import dev.insight.review.OutlineDeclaration
import dev.insight.review.SourceOutline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private val LOG = logger<AtomSourceFile>()

/**
 * Leaf declarations of [outline]: containers in [OUTLINE_CONTAINER_KINDS] with children decompose into their members
 * (including properties, constants, variables, type aliases, and callables), while empty containers and all other
 * declarations stay single leaves.
 */
internal fun outlineAtomDeclarations(outline: SourceOutline): List<AtomDeclaration> {
    val result = mutableListOf<AtomDeclaration>()

    fun emit(
        decl: OutlineDeclaration,
        owners: List<String>,
    ) {
        val qName = (owners + decl.name).joinToString(".")
        if (decl.kind in OUTLINE_CONTAINER_KINDS && decl.children.isNotEmpty()) {
            val nextOwners = owners + decl.name
            for (child in decl.children) emit(child, nextOwners)
        } else {
            result += AtomDeclaration(qName, decl.kind.unit, decl.lines)
        }
    }
    for (decl in outline.declarations) emit(decl, emptyList())
    return result
}

/** First lines of container declarations in [outline] that decomposed into child members. */
internal fun outlineContainerHeaderLines(outline: SourceOutline): Set<Int> {
    val result = HashSet<Int>()

    fun visit(decl: OutlineDeclaration) {
        if (decl.kind in OUTLINE_CONTAINER_KINDS && decl.children.isNotEmpty()) {
            result += decl.lines.first
            for (child in decl.children) visit(child)
        }
    }
    for (decl in outline.declarations) visit(decl)
    return result
}

/** Builds an [AtomSourceFile] from [outline], carrying leaf declarations and decomposed container header lines. */
internal fun outlineAtomSourceFile(
    path: String,
    text: String,
    outline: SourceOutline?,
    source: CodeFile? = null,
): AtomSourceFile =
    AtomSourceFile(
        path = path,
        text = text,
        declarations = outline?.let(::outlineAtomDeclarations),
        containerHeaderLines = outline?.let(::outlineContainerHeaderLines).orEmpty(),
        source = source,
    )

/**
 * Reads [files]' leaf declarations from PSI with [codeStructure], parsing each file in its own short read action on
 * [kotlinx.coroutines.Dispatchers.Default]; call it from any coroutine, not under a read action. Containers decompose
 * into their members; a file without language support gets null declarations.
 */
suspend fun atomSourceFiles(
    project: Project,
    files: List<CodeFile>,
): List<AtomSourceFile> =
    withContext(Dispatchers.Default) {
        val fileTypeManager = FileTypeManager.getInstance()
        files.map { file ->
            currentCoroutineContext().ensureActive()
            val name = file.path.substringAfterLast('/')
            val type = fileTypeManager.getFileTypeByFileName(name)
            val text = file.text
            val outline =
                readAction {
                    try {
                        codeStructure(project, name, type, text)?.outline
                    } catch (e: Throwable) {
                        if (e is ControlFlowException || e is CancellationException) throw e
                        LOG.warn("Could not parse PSI outline for ${file.path}", e)
                        null
                    }
                }
            outlineAtomSourceFile(file.path, text, outline, file)
        }
    }

/** [atomSourceFiles] turned into atoms; see [sourceAtoms]. */
suspend fun codeAtoms(
    project: Project,
    files: List<CodeFile>,
    options: AtomExtractOptions = AtomExtractOptions(),
): List<ReviewAtom> = sourceAtoms(atomSourceFiles(project, files), options)
