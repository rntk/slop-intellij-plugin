package dev.insight.callgraph

import com.intellij.lang.LanguageUtil
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.ModificationTracker
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiRecursiveElementWalkingVisitor
import com.intellij.psi.PsiReference
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import dev.insight.agent.ProjectDataPaths
import dev.insight.core.PsiLines
import dev.insight.core.sortedByKeyOnce
import dev.insight.core.textPrefix
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.CallGraphResult
import dev.insight.graph.CallOccurrence
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind

/** Builds a complete snapshot of supported project source, including disconnected declarations. Read action only. */
object ProjectGraphAnalyzer {
    private val supports get() = CallGraphLanguageSupport.EP_NAME.extensionList

    /** Candidates kept for a call the user resolves by picking one; see [CallOccurrence.choices]. */
    internal const val MAX_CHOICES = 40

    fun declarations(file: PsiFile): List<PsiElement> = declarations(file, file.callGraphSupports())

    internal fun declarations(
        file: PsiFile,
        supports: List<CallGraphLanguageSupport>,
    ): List<PsiElement> {
        if (supports.isEmpty()) return emptyList()
        val elements = mutableListOf<PsiElement>(file)
        file.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    if (element !is PsiFile && kind(element, supports) != null) elements += element
                    super.visitElement(element)
                }
            },
        )
        return elements
    }

    internal fun kind(
        element: PsiElement,
        supports: List<CallGraphLanguageSupport> = this.supports,
    ): SymbolKind? = if (element is PsiFile) SymbolKind.FILE else supports.firstNotNullOfOrNull { it.symbolKind(element) }

    internal fun relationKind(element: PsiElement): RelationKind? = supports.firstNotNullOfOrNull { it.relationKind(element) }

    internal fun source(element: PsiElement): PsiElement = supports.firstNotNullOfOrNull { it.unwrap(element) } ?: element.navigationElement

    internal data class FileSyntax(
        val declarations: List<PsiElement>,
        val sites: List<RelationSite>,
    )

    internal data class RelationSite(
        val element: PsiElement,
        val enclosingDeclaration: PsiElement,
        val kind: SymbolKind?,
        val relation: RelationKind?,
    ) {
        val owner get() = if (element !is PsiFile && kind != null) element else enclosingDeclaration
    }

    /** Only local syntax is cached. An edit elsewhere can change a call or reference in this file. */
    internal fun fileSyntax(file: PsiFile): FileSyntax =
        CachedValuesManager.getCachedValue(file) {
            val extensions = supports
            val languageSupports = extensions.filter { it.supportsFile(file) }
            val declarations = mutableListOf<PsiElement>()
            val sites = mutableListOf<RelationSite>()
            if (languageSupports.isNotEmpty()) {
                declarations += file
                file.accept(
                    object : PsiRecursiveElementWalkingVisitor() {
                        private val parents = ArrayDeque<RelationSite>()
                        private var commentDepth = 0

                        override fun visitElement(element: PsiElement) {
                            ProgressManager.checkCanceled()
                            val symbol = kind(element, languageSupports)
                            if (element !is PsiFile && symbol != null) declarations += element
                            if (element is PsiComment) commentDepth++
                            val parent = parents.lastOrNull()
                            val enclosing = if (parent == null || parent.element is PsiFile) file else parent.owner
                            val relation =
                                if (element !== file && commentDepth == 0) {
                                    languageSupports.firstNotNullOfOrNull { it.relationKind(element) } ?: parent?.relation
                                } else {
                                    null
                                }
                            val site = RelationSite(element, enclosing, symbol, relation)
                            if (commentDepth == 0 && matters(element, symbol)) sites += site
                            parents.addLast(site)
                            super.visitElement(element)
                        }

                        /**
                         * Call sites and imports are always composite PSI, so a leaf (whitespace, keyword, punctuation,
                         * identifier) only yields relations as a declaration or through its own references. Skipping
                         * the rest keeps most of the file's elements out of the cached list.
                         */
                        private fun matters(
                            element: PsiElement,
                            symbol: SymbolKind?,
                        ): Boolean =
                            element === file ||
                                element.firstChild != null ||
                                symbol != null ||
                                (element !is PsiWhiteSpace && element.navigationReferences(languageSupports).isNotEmpty())

                        override fun elementFinished(element: PsiElement) {
                            parents.removeLast()
                            if (element is PsiComment) commentDepth--
                        }
                    },
                )
            }
            // Compare identities without retaining extensions from a dynamically unloaded language plugin.
            val stamp = ModificationTracker { extensionStamp() }
            CachedValueProvider.Result.create(FileSyntax(declarations, sites), file, stamp)
        }

    internal fun extensionStamp(): Long = supports.fold(1L) { stamp, support -> 31 * stamp + System.identityHashCode(support) }

    internal fun key(element: PsiElement): Triple<String, Int, SymbolKind>? {
        val target = source(element)
        return target.containingFile
            ?.virtualFile
            ?.path
            ?.let { Triple(it, target.textOffset, kind(target) ?: return null) }
    }

    /** References are attributed to the nearest declaration, including property initializers and local functions. */
    fun relations(
        file: PsiFile,
        occurrence: (PsiElement, PsiElement, CallResolution) -> Unit = { _, _, _ -> },
        scope: PsiElement = file,
        foldFunctions: Boolean = false,
        emit: (PsiElement, PsiElement, RelationKind) -> Unit,
    ) = relationsWithSites(file, occurrence, scope, foldFunctions) { from, to, relation, _ -> emit(from, to, relation) }

    /**
     * The fourth callback argument identifies the source occurrence within the analyzed file.
     * With [inferredOnly], relations matched only by member name (see [CallResolution.byName]) are not emitted;
     * [occurrence] still receives every call.
     */
    internal fun relationsWithSites(
        file: PsiFile,
        occurrence: (PsiElement, PsiElement, CallResolution) -> Unit = { _, _, _ -> },
        scope: PsiElement = file,
        foldFunctions: Boolean = false,
        lineRange: TextRange? = null,
        inferredOnly: Boolean = false,
        supports: List<CallGraphLanguageSupport> = file.callGraphSupports(),
        syntax: FileSyntax? = null,
        onReference: (PsiReference, List<PsiElement>) -> Unit = { _, _ -> },
        emit: (PsiElement, PsiElement, RelationKind, PsiElement) -> Unit,
    ) {
        fun resolve(site: RelationSite) {
            val (element, enclosingDeclaration, kind, relation) = site
            val inRange = lineRange == null || element.textOffset in lineRange.startOffset..lineRange.endOffset
            if (inRange && element !== file && kind != null) emit(enclosingDeclaration, element, RelationKind.CONTAINS, element)
            if (inRange && kind == SymbolKind.FUNCTION) {
                for (method in supports.flatMap { it.superMethods(element) }) {
                    emit(element, source(method), RelationKind.INHERITS, element)
                }
            }
            val from = if (relation == RelationKind.IMPORT || element is PsiFile) file else site.owner
            val call =
                if (lineRange == null || element.textRange.startOffset in lineRange.startOffset until lineRange.endOffset) {
                    supports.firstNotNullOfOrNull { it.callSite(element) }
                } else {
                    null
                }
            if (call != null) {
                occurrence(from, element, call)
                val callKind = relationOf(call.operation)
                if (!inferredOnly || !call.byName) call.targets.forEach { emit(from, source(it), relation ?: callKind, call.callee) }
            }
            if (inRange && relation == RelationKind.IMPORT && element !is PsiFile) {
                supports.firstNotNullOfOrNull { it.unwrapImport(element) }?.let { imported ->
                    emit(from, source(imported), RelationKind.IMPORT, element)
                }
            }
            for (reference in element.navigationReferences(supports)) {
                if (lineRange != null) {
                    val range = referenceRange(reference) ?: continue
                    if (range.startOffset < lineRange.startOffset || range.endOffset > lineRange.endOffset) continue
                }
                val targets = resolveTargets(reference, inferredOnly)
                onReference(reference, targets)
                for (target in targets) emit(from, source(target), relation ?: RelationKind.REFERENCE, reference.element)
            }
        }
        if (syntax != null) {
            for (site in syntax.sites) {
                ProgressManager.checkCanceled()
                resolve(site)
            }
            return
        }

        fun owner(element: PsiElement?): PsiElement {
            var current = element
            while (current != null && current !is PsiFile) {
                if (kind(current, supports) != null) return current
                current = current.parent
            }
            return file
        }
        scope.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    if (element is PsiComment) return
                    val bounds = element.textRange
                    if (lineRange != null &&
                        (bounds.endOffset <= lineRange.startOffset || bounds.startOffset >= lineRange.endOffset)
                    ) {
                        return
                    }
                    val kind = kind(element, supports)
                    if (foldFunctions && element !== scope && kind == SymbolKind.FUNCTION) {
                        headlineReferences(element, supports) { target -> emit(element, source(target), RelationKind.REFERENCE, element) }
                        return
                    }
                    var context: PsiElement? = element
                    var relation: RelationKind? = null
                    while (context != null && context !== file && relation == null) {
                        relation = supports.firstNotNullOfOrNull { it.relationKind(context) }
                        context = context.parent
                    }
                    resolve(RelationSite(element, owner(element.parent), kind, relation))
                    super.visitElement(element)
                }
            },
        )
    }

    /** Only the line displayed for a folded declaration; never resolve calls or visit hidden body lines. */
    private fun headlineReferences(
        declaration: PsiElement,
        supports: List<CallGraphLanguageSupport>,
        emit: (PsiElement) -> Unit,
    ) {
        // Lines come from the PSI's own text so they match its offsets even when the document is not committed.
        val file = declaration.containingFile ?: return
        val line = PsiLines.lineOf(file, declaration.textOffset)
        val start = PsiLines.lineStart(file, line)
        val end = PsiLines.lineEnd(file, line)
        declaration.accept(
            object : PsiRecursiveElementWalkingVisitor() {
                override fun visitElement(element: PsiElement) {
                    ProgressManager.checkCanceled()
                    if (element is PsiComment || element.textRange.endOffset <= start || element.textRange.startOffset >= end) return
                    for (reference in element.navigationReferences(supports)) {
                        val range = referenceRange(reference) ?: continue
                        if (range.startOffset < start || range.endOffset > end) continue
                        resolveTargets(reference)
                            .filter {
                                kind(source(it)) in setOf(SymbolKind.CLASS, SymbolKind.PROPERTY, SymbolKind.SYMBOL)
                            }.forEach(emit)
                    }
                    super.visitElement(element)
                }
            },
        )
    }

    fun build(
        project: Project,
        progress: (String) -> Unit = {},
    ): CallGraphResult = buildFiles(project, null, progress = progress)

    /** Resolves all bodies in the selected files, keeping boundary declarations for references. Read action only. */
    internal fun buildFileSet(
        project: Project,
        files: List<PsiFile>,
    ): CallGraphResult = buildFiles(project, files, foldFunctions = false) { ProgressManager.checkCanceled() }

    /**
     * A file-local snapshot; target bodies are never resolved, and neither are functions folded inside [scope] unless
     * [foldFunctions] is false. Read action only.
     */
    internal fun buildScope(
        project: Project,
        scope: PsiElement,
        declarationsOnly: Boolean = false,
        foldFunctions: Boolean = true,
    ): CallGraphResult {
        val source = explorationSource(scope)
        val lineRange = if (!declarationsOnly && !foldFunctions && source !is PsiFile) shownLineRange(source) else null
        val analyzed = if (lineRange != null) shownContainer(source, lineRange) else source
        return buildFiles(project, listOf(scope.containingFile), analyzed, declarationsOnly, foldFunctions, lineRange)
    }

    private fun shownLineRange(element: PsiElement): TextRange? {
        val file = element.containingFile ?: return null
        val range = element.textRange
        val textLength = file.viewProvider.contents.length
        val start = range.startOffset.coerceIn(0, textLength)
        val end = (range.endOffset - 1).coerceIn(start, textLength)
        val first = PsiLines.lineOf(file, start)
        val last = PsiLines.lineOf(file, end)
        return TextRange(PsiLines.lineStart(file, first), PsiLines.lineEnd(file, last))
    }

    internal fun shownContainer(
        element: PsiElement,
        lineRange: TextRange,
    ): PsiElement {
        val file = element.containingFile ?: return element
        val chars = file.viewProvider.contents
        var start = lineRange.startOffset.coerceIn(0, chars.length)
        var end = lineRange.endOffset.coerceIn(start, chars.length)
        while (start < end && chars[start].isWhitespace()) start++
        while (end > start && chars[end - 1].isWhitespace()) end--
        var container = element
        while (container !is PsiFile &&
            container.parent != null &&
            (container.textRange.startOffset > start || container.textRange.endOffset < end)
        ) {
            container = container.parent
        }
        return container
    }

    /** Supported, non-internal project content files sorted by path. Read action only. */
    internal fun projectFiles(project: Project): List<VirtualFile> {
        val manager = PsiManager.getInstance(project)
        val supports = supports
        if (supports.isEmpty()) return emptyList()
        val files = mutableListOf<VirtualFile>()
        ProjectFileIndex.getInstance(project).iterateContent { virtualFile ->
            ProgressManager.checkCanceled()
            if (virtualFile.isDirectory || ProjectDataPaths.isInternal(virtualFile.path)) return@iterateContent true
            val type = virtualFile.fileType
            if (type.isBinary) return@iterateContent true
            val language = LanguageUtil.getLanguageForPsi(project, virtualFile, type)
            if (language != null && supports.none { it.supportsLanguage(language) }) return@iterateContent true
            // Non-language file types can still have a PSI view provider. Check those and supported dialects against PSI.
            if (manager.findFile(virtualFile)?.let { file -> supports.any { it.supportsFile(file) } } == true) files += virtualFile
            true
        }
        return files.sortedByKeyOnce { it.path }
    }

    /**
     * The application graph with each file read and resolved in its own [read] action, so a write action restarts one
     * file rather than the whole build, and no parsed tree is kept between files.
     */
    internal suspend fun buildInSteps(
        project: Project,
        progress: (String) -> Unit = {},
        previous: ProjectGraphSnapshot? = null,
        onSnapshot: (ProjectGraphSnapshot) -> Unit = {},
        read: suspend (() -> Unit) -> Unit = { block -> smartReadAction(project) { block() } },
    ): CallGraphResult {
        progress("Finding supported project files")
        var paths = emptyList<VirtualFile>()
        var extStamp = 0L
        var rootStamp = 0L
        read {
            paths = projectFiles(project)
            extStamp = extensionStamp()
            rootStamp = ProjectRootManager.getInstance(project).modificationCount
        }
        val builder = ProjectGraphBuilder(project)
        val manager = PsiManager.getInstance(project)

        suspend fun step(
            file: VirtualFile,
            action: (PsiFile) -> Unit,
        ) {
            val checkpoint = builder.checkpoint()
            read {
                // A restarted read action repeats the step from the same state.
                builder.rollback(checkpoint)
                file.takeIf { it.isValid }?.let(manager::findFile)?.let(action)
            }
        }
        for (file in paths) {
            progress("Reading declarations: ${file.path}")
            step(file, builder::addDeclarations)
        }
        val invalidation = ProjectGraphInvalidation.compute(previous, extStamp, rootStamp, builder.fileStamps, builder.fileDeclarations)
        paths.forEachIndexed { index, file ->
            progress("Resolving references (${index + 1}/${paths.size}): ${file.path}")
            val cached = invalidation.reusable(file.path)
            if (cached != null) {
                if (cached.boundaryNodes.isEmpty() && cached.unresolvedNodes.isEmpty()) {
                    if (builder.replayPure(cached)) return@forEachIndexed
                } else {
                    var replayed = false
                    val checkpoint = builder.checkpoint()
                    read {
                        builder.rollback(checkpoint)
                        replayed = builder.replayWithPointers(cached)
                        // The resolution below checkpoints afresh, so leave nothing of a failed replay behind.
                        if (!replayed) builder.rollback(checkpoint)
                    }
                    if (replayed) return@forEachIndexed
                }
            }
            step(file) { builder.resolve(it, recordSnapshot = true) }
        }
        onSnapshot(builder.snapshot(extStamp, rootStamp))
        progress("Finalizing graph: ${builder.size} symbols")
        return builder.finish()
    }

    private fun buildFiles(
        project: Project,
        selectedFiles: List<PsiFile>?,
        scope: PsiElement? = null,
        declarationsOnly: Boolean = false,
        foldFunctions: Boolean = true,
        lineRange: TextRange? = null,
        progress: (String) -> Unit = {},
    ): CallGraphResult {
        progress("Finding supported project files")
        val manager = PsiManager.getInstance(project)
        val files =
            selectedFiles?.filter { file ->
                val virtual = file.virtualFile
                (virtual == null || !ProjectDataPaths.isInternal(virtual.path)) && supports.any { it.supportsFile(file) }
            } ?: projectFiles(project).mapNotNull(manager::findFile)
        val builder = ProjectGraphBuilder(project, selectedFiles != null, foldFunctions, lineRange)
        for (file in files.sortedByKeyOnce { it.virtualFile.path }) {
            progress("Reading declarations: ${file.virtualFile.path}")
            builder.addDeclarations(file)
        }
        if (!declarationsOnly) {
            files.forEachIndexed { index, file ->
                progress("Resolving references (${index + 1}/${files.size}): ${file.virtualFile.path}")
                builder.resolve(file, scope ?: file)
            }
        }
        progress("Finalizing graph: ${builder.size} symbols")
        return builder.finish()
    }
}

/**
 * Accumulates a graph file by file, holding plain node data and smart pointers rather than PSI, so steps can run in
 * separate read actions. A step interrupted by a write action is [rollback]ed to its [checkpoint] and repeated.
 * [selected] keeps boundary declarations outside the analyzed files and folds functions when [foldFunctions].
 */
internal class ProjectGraphBuilder(
    private val project: Project,
    private val selected: Boolean = false,
    private val foldFunctions: Boolean = true,
    private val lineRange: TextRange? = null,
) {
    private val analyzer = ProjectGraphAnalyzer
    private val pointerManager = SmartPointerManager.getInstance(project)
    private val nodes = mutableListOf<CallGraphNode>()
    private val nodeKeys = mutableListOf<NodeKey?>()
    private val pointers = mutableListOf<SmartPsiElementPointer<PsiElement>>()
    private val isFile = mutableListOf<Boolean>()
    private val ids = hashMapOf<Triple<String, Int, SymbolKind>, Int>()

    /** Each [ids] assignment with the id it replaced, so a rollback can restore it. */
    private val idLog = mutableListOf<Pair<Triple<String, Int, SymbolKind>, Int?>>()
    private val edges = linkedSetOf<CallGraphEdge>()
    private val edgeLog = mutableListOf<CallGraphEdge>()
    private val occurrences = mutableListOf<CallOccurrence>()

    /** Analyzed file ids with their directory, for package imports that resolve to a directory. */
    private val analyzedFiles = mutableListOf<Pair<String?, Int>>()
    private val filesByDirectory by lazy { analyzedFiles.groupBy({ it.first }) { it.second } }
    private val boundaryKeys = hashSetOf<NodeKey>()
    private val boundaryKeyLog = mutableListOf<NodeKey>()
    internal val fileStamps = linkedMapOf<String, FileStamp>()
    private val fileStampsLog = mutableListOf<String>()
    internal val fileDeclarations = linkedMapOf<String, List<DeclarationSignature>>()
    private val cachedResolutions = linkedMapOf<String, CachedFileResolution>()
    private val cachedResolutionsLog = mutableListOf<String>()

    private var edgeListener: ((CallGraphEdge) -> Unit)? = null
    private var boundaryKeyListener: ((Int, NodeKey) -> Unit)? = null
    private var fileRefListener: ((String) -> Unit)? = null

    data class Checkpoint(
        val nodes: Int,
        val ids: Int,
        val edges: Int,
        val occurrences: Int,
        val files: Int,
        val boundaryKeys: Int,
        val stamps: Int,
        val cached: Int,
    )

    val size get() = nodes.size

    fun checkpoint() =
        Checkpoint(
            nodes.size,
            idLog.size,
            edgeLog.size,
            occurrences.size,
            analyzedFiles.size,
            boundaryKeyLog.size,
            fileStampsLog.size,
            cachedResolutionsLog.size,
        )

    fun rollback(checkpoint: Checkpoint) {
        while (pointers.size > checkpoint.nodes) pointerManager.removePointer(pointers.removeAt(pointers.lastIndex))
        while (nodes.size > checkpoint.nodes) {
            nodes.removeAt(nodes.lastIndex)
            nodeKeys.removeAt(nodeKeys.lastIndex)
            isFile.removeAt(isFile.lastIndex)
        }
        while (idLog.size > checkpoint.ids) {
            val (key, previous) = idLog.removeAt(idLog.lastIndex)
            if (previous == null) ids.remove(key) else ids[key] = previous
        }
        while (edgeLog.size > checkpoint.edges) edges.remove(edgeLog.removeAt(edgeLog.lastIndex))
        while (occurrences.size > checkpoint.occurrences) occurrences.removeAt(occurrences.lastIndex)
        while (analyzedFiles.size > checkpoint.files) analyzedFiles.removeAt(analyzedFiles.lastIndex)
        while (boundaryKeyLog.size > checkpoint.boundaryKeys) boundaryKeys.remove(boundaryKeyLog.removeAt(boundaryKeyLog.lastIndex))
        while (fileStampsLog.size > checkpoint.stamps) {
            val path = fileStampsLog.removeAt(fileStampsLog.lastIndex)
            fileStamps.remove(path)
            fileDeclarations.remove(path)
        }
        while (cachedResolutionsLog.size > checkpoint.cached) {
            cachedResolutions.remove(cachedResolutionsLog.removeAt(cachedResolutionsLog.lastIndex))
        }
    }

    private fun edge(edge: CallGraphEdge) {
        if (edges.add(edge)) edgeLog += edge
        edgeListener?.invoke(edge)
    }

    private fun assign(
        key: Triple<String, Int, SymbolKind>,
        id: Int,
    ) {
        idLog += key to ids.put(key, id)
    }

    /** Describes [element] now, while it is readable, and keeps only a pointer to it. */
    private fun register(
        element: PsiElement,
        key: Triple<String, Int, SymbolKind>? = analyzer.key(element),
        unresolved: String? = null,
    ): Int {
        val id = nodes.size
        val type = analyzer.kind(element) ?: SymbolKind.SYMBOL
        var level = 0
        var parent = element.parent
        while (parent != null) {
            if (analyzer.kind(parent) != null) level++
            parent = parent.parent
        }
        val node =
            CallGraphAnalyzer
                .describe(
                    project,
                    element,
                    id,
                    level,
                ).copy(kind = type, filePath = element.containingFile?.virtualFile?.path)
        nodes +=
            when {
                unresolved != null -> node.copy(name = unresolved, kind = SymbolKind.SYMBOL, inProject = false, unresolved = true)
                // Some languages present files as module names (Python shows `util` for util.py); always show the file name.
                element is PsiFile -> node.copy(name = element.name)
                !node.inProject -> node.copy(signature = element.textPrefix(400).substringBefore('\n').trim())
                else -> node
            }
        nodeKeys += key
        isFile += element is PsiFile
        pointers += pointerManager.createSmartPsiElementPointer(element)
        key?.let { assign(it, id) }
        return id
    }

    private fun id(element: PsiElement) = analyzer.key(element)?.let(ids::get)

    /** Registers the declarations of [file]; every file must be added before any is [resolve]d. */
    fun addDeclarations(file: PsiFile) {
        val declarations = if (selected) analyzer.declarations(file) else analyzer.fileSyntax(file).declarations
        val path = file.virtualFile?.path
        val signatures = if (!selected && path != null) ArrayList<DeclarationSignature>(declarations.size) else null
        declarations.forEach { element ->
            val id = register(element)
            if (signatures != null) {
                val node = nodes[id]
                val header = if (node.kind == SymbolKind.CLASS) element.textPrefix(200).substringBefore('{').trim() else null
                signatures += DeclarationSignature(node.kind, node.name, node.container, header)
            }
        }
        if (path != null && signatures != null) {
            fileStamps[path] = FileStamp(file.modificationStamp, file.virtualFile.modificationStamp)
            fileDeclarations[path] = signatures
            fileStampsLog += path
        }
        id(file)?.let { analyzedFiles += file.virtualFile?.parent?.path to it }
        // Containment is available before any branch needs reference resolution.
        if (selected) {
            for (element in declarations) {
                if (element is PsiFile) continue
                val parent = generateSequence(element.parent) { it.parent }.firstOrNull { analyzer.kind(it) != null }
                val from = parent?.let(::id)
                val to = id(element)
                if (from != null && to != null) edge(CallGraphEdge(from, to, RelationKind.CONTAINS))
            }
        }
    }

    private val boundaryParents = hashMapOf<NodeKey, NodeKey>()

    private fun targetId(
        element: PsiElement,
        boundary: Boolean = false,
    ): Int? {
        val target = analyzer.source(element)
        id(target)?.let { existing ->
            target.containingFile
                ?.virtualFile
                ?.path
                ?.let { fileRefListener?.invoke(it) }
            nodeKeys[existing]?.let { k -> if (k in boundaryKeys) boundaryKeyListener?.invoke(existing, k) }
            return existing
        }
        // Implicit constructors may have no declaration node; use their source class.
        if (!boundary && analyzer.kind(target) == null) {
            var parent = target.parent
            while (parent != null && parent !is PsiFile) {
                id(parent)?.let { existing ->
                    parent.containingFile
                        ?.virtualFile
                        ?.path
                        ?.let { fileRefListener?.invoke(it) }
                    return existing
                }
                parent = parent.parent
            }
        }
        if (!boundary || !target.isValid) return null
        val path = target.containingFile?.virtualFile?.path ?: return null
        fileRefListener?.invoke(path)
        val targetKey = Triple(path, target.textOffset, analyzer.kind(target) ?: SymbolKind.SYMBOL)
        ids[targetKey]?.let { existing ->
            if (targetKey in boundaryKeys) boundaryKeyListener?.invoke(existing, targetKey)
            return existing
        }
        val id = register(target, targetKey)
        if (boundaryKeys.add(targetKey)) boundaryKeyLog += targetKey
        // Retain the declaration's owners, without scanning sibling declarations or library bodies.
        if (target !is PsiFile) {
            generateSequence(target.parent) { it.parent }.firstOrNull { analyzer.kind(it) != null }?.let { parent ->
                targetId(parent, boundary = true)?.let { parentId ->
                    nodeKeys[parentId]?.let { parentKey -> boundaryParents[targetKey] = parentKey }
                    edge(CallGraphEdge(parentId, id, RelationKind.CONTAINS))
                }
            }
        }
        boundaryKeyListener?.invoke(id, targetKey)
        return id
    }

    /** Resolves the references and calls of [file] within [scope]. */
    fun resolve(
        file: PsiFile,
        scope: PsiElement = file,
        recordSnapshot: Boolean = false,
    ) {
        val supports = file.callGraphSupports()
        val filePath = file.virtualFile?.path
        val referencedFiles = hashSetOf<String>()
        val referencedDirectories = hashSetOf<String>()
        val referencedNames = hashSetOf<String>()
        var hasUnresolved = false
        val boundaryNodes = mutableListOf<CachedBoundaryNode>()
        val seenBoundaryKeys = hashSetOf<NodeKey>()
        val unresolvedNodes = mutableListOf<CachedUnresolvedNode>()
        val unresolvedIndexOf = hashMapOf<Int, Int>()
        val cachedEdges = mutableListOf<CachedEdge>()
        val cachedUnresolvedEdges = mutableListOf<CachedUnresolvedEdge>()
        val cachedDirEdges = mutableListOf<CachedDirectoryEdge>()
        val cachedOccurrences = mutableListOf<CachedOccurrence>()

        fun recordBoundary(
            id: Int,
            key: NodeKey,
        ) {
            if (!seenBoundaryKeys.add(key)) return
            val parentKey = boundaryParents[key]
            if (parentKey != null) {
                ids[parentKey]?.let { parentId -> recordBoundary(parentId, parentKey) }
                cachedEdges += CachedEdge(parentKey, key, RelationKind.CONTAINS)
            }
            boundaryNodes += CachedBoundaryNode(key, nodes[id], pointers[id])
        }

        if (recordSnapshot) {
            fileRefListener = { path -> if (path != filePath) referencedFiles += path }
            boundaryKeyListener = { id, key -> recordBoundary(id, key) }
            edgeListener = { e ->
                val fromKey = nodeKeys.getOrNull(e.caller)
                if (fromKey != null) {
                    val unIdx = unresolvedIndexOf[e.callee]
                    if (unIdx != null) {
                        cachedUnresolvedEdges += CachedUnresolvedEdge(fromKey, unIdx, e.kind)
                    } else {
                        val toKey = nodeKeys.getOrNull(e.callee)
                        if (toKey != null) cachedEdges += CachedEdge(fromKey, toKey, e.kind)
                    }
                }
            }
        }
        try {
            analyzer.relationsWithSites(
                file,
                occurrence = { from, site, resolution ->
                    val owner = id(from) ?: return@relationsWithSites
                    val scopeElement =
                        generateSequence(site.parent) { it.parent }.firstOrNull {
                            it is PsiFile || analyzer.kind(it, supports) in setOf(SymbolKind.FUNCTION, SymbolKind.CLASS)
                        } ?: file
                    val scopeId = id(scopeElement) ?: owner
                    val targets = resolution.targets.mapNotNull { targetId(it, boundary = true) }.distinct()

                    fun bindings(expression: PsiElement?) =
                        expression
                            ?.navigationReferences(supports)
                            .orEmpty()
                            .flatMap(::resolveTargets)
                            .mapNotNull { targetId(it, boundary = true) }
                            .distinct()
                    val receivers = bindings(resolution.receiver)
                    val bindings = bindings(resolution.callee)
                    // A call through a callable value (parameter, property, variable) continues at that binding, like Go to Declaration.
                    val held = heldBindings(targets, bindings) { isFile[it] }
                    // Too generic to link, but the user may pick one; project declarations first, bounded so names like `get` stay cheap.
                    val choices =
                        if (targets.isEmpty()) {
                            resolution.choices
                                .sortedByDescending { CallGraphAnalyzer.isInProject(project, it) }
                                .take(ProjectGraphAnalyzer.MAX_CHOICES)
                                .mapNotNull { targetId(it, boundary = true) }
                                .distinct()
                        } else {
                            emptyList()
                        }
                    val missing =
                        if (targets.isEmpty() && held.isEmpty()) {
                            register(site, key = null, unresolved = resolution.callee.textPrefix(200))
                                .also {
                                    if (recordSnapshot) {
                                        unresolvedIndexOf[it] = unresolvedNodes.size
                                        unresolvedNodes += CachedUnresolvedNode(nodes[it], pointers[it])
                                    }
                                    edge(CallGraphEdge(owner, it, RelationKind.CONTAINS))
                                }
                        } else {
                            null
                        }
                    val record =
                        CallOccurrence(
                            owner,
                            scopeId,
                            file.virtualFile.path,
                            site.textRange.startOffset,
                            site.textRange.endOffset,
                            resolution.callee.textPrefix(200),
                            site.textPrefix(600),
                            resolution.operation,
                            targets,
                            missing,
                            resolution.receiver?.textPrefix(200),
                            receivers,
                            bindings,
                            CallSiteAnalyzer.frames(site, scopeElement, supports),
                            resolution.receiverType,
                            unresolvedReason(targets, resolution.targets.size),
                            resolution.byName,
                            held,
                            choices,
                        )
                    occurrences += record
                    if (recordSnapshot) {
                        collectIdentifiers(record.expression, referencedNames)
                        record.receiver?.let { collectIdentifiers(it, referencedNames) }
                        if (targets.isEmpty()) hasUnresolved = true
                        cachedOccurrences +=
                            CachedOccurrence(
                                ownerKey = nodeKeys[owner]!!,
                                scopeKey = nodeKeys[scopeId]!!,
                                filePath = record.filePath,
                                startOffset = record.startOffset,
                                endOffset = record.endOffset,
                                expression = record.expression,
                                text = record.text,
                                operation = record.operation,
                                targetKeys = targets.mapNotNull { nodeKeys[it] },
                                unresolvedIndex = missing?.let { unresolvedIndexOf[it] },
                                receiver = record.receiver,
                                receiverTargetKeys = receivers.mapNotNull { nodeKeys[it] },
                                bindingKeys = bindings.mapNotNull { nodeKeys[it] },
                                frames = record.frames,
                                receiverType = record.receiverType,
                                unresolvedReason = record.unresolvedReason,
                                byName = record.byName,
                                heldByKeys = held.mapNotNull { nodeKeys[it] },
                                choiceKeys = choices.mapNotNull { nodeKeys[it] },
                            )
                    }
                    val relation = relationOf(resolution.operation)
                    record.displayTargets.forEach { edge(CallGraphEdge(owner, it, relation)) }
                },
                scope = scope,
                foldFunctions = selected && foldFunctions,
                lineRange = lineRange,
                supports = supports,
                syntax = if (selected) null else analyzer.fileSyntax(file),
                onReference = { reference, resolvedTargets ->
                    if (recordSnapshot) {
                        collectIdentifiers(reference.element.textPrefix(200), referencedNames)
                        if (resolvedTargets.isEmpty()) hasUnresolved = true
                    }
                },
            ) { from, to, relation, _ ->
                val fromId = id(from)
                // Package imports (for example Go) resolve to a directory: link every graph file directly inside it.
                if (to is PsiDirectory) {
                    val dirPath = to.virtualFile.path
                    val toIds = filesByDirectory[dirPath].orEmpty()
                    if (recordSnapshot) {
                        referencedDirectories += dirPath
                        fromId?.let { nodeKeys.getOrNull(it) }?.let { fromKey ->
                            cachedDirEdges += CachedDirectoryEdge(fromKey, dirPath, relation)
                        }
                    }
                    if (fromId != null) toIds.forEach { edge(CallGraphEdge(fromId, it, relation)) }
                } else {
                    val toId = targetId(to, boundary = selected)
                    if (fromId != null && toId != null) edge(CallGraphEdge(fromId, toId, relation))
                }
            }
        } finally {
            fileRefListener = null
            boundaryKeyListener = null
            edgeListener = null
        }
        if (recordSnapshot && filePath != null) {
            val stamp = fileStamps[filePath] ?: FileStamp(file.modificationStamp, file.virtualFile.modificationStamp)
            val cached =
                CachedFileResolution(
                    filePath = filePath,
                    fileStamp = stamp,
                    declarations = fileDeclarations[filePath].orEmpty(),
                    referencedFiles = referencedFiles,
                    referencedDirectories = referencedDirectories,
                    referencedNames = referencedNames,
                    hasUnresolved = hasUnresolved,
                    boundaryNodes = boundaryNodes,
                    unresolvedNodes = unresolvedNodes,
                    unresolvedEdges = cachedUnresolvedEdges,
                    edges = cachedEdges.distinct(),
                    directoryEdges = cachedDirEdges.distinct(),
                    occurrences = cachedOccurrences,
                )
            cachedResolutions[filePath] = cached
            cachedResolutionsLog += filePath
        }
    }

    /** Replays a cached file resolution that has no smart pointers (pure memory, no read action needed). */
    fun replayPure(cached: CachedFileResolution): Boolean {
        if (cached.boundaryNodes.isNotEmpty() || cached.unresolvedNodes.isNotEmpty()) return false
        return replayCached(cached, unresolvedIds = emptyList())
    }

    /**
     * Replays a cached file resolution that may contain boundary or unresolved smart pointers. Read action only.
     * Resolves every pointer before touching the graph, so a stale pointer leaves the builder unchanged.
     */
    fun replayWithPointers(cached: CachedFileResolution): Boolean {
        val targets = replayTargets(cached, { ids[it] != null }) { it.element?.takeIf(PsiElement::isValid) } ?: return false
        for ((bn, element) in targets.boundary) {
            val newId = nodes.size
            nodes += bn.node.copy(id = newId)
            nodeKeys += bn.key
            isFile += false
            pointers += pointerManager.createSmartPsiElementPointer(element)
            assign(bn.key, newId)
            if (boundaryKeys.add(bn.key)) boundaryKeyLog += bn.key
        }
        val unresolvedIds = ArrayList<Int>(cached.unresolvedNodes.size)
        for ((un, element) in cached.unresolvedNodes.zip(targets.unresolved)) {
            val newId = nodes.size
            nodes += un.node.copy(id = newId)
            nodeKeys += null
            isFile += false
            pointers += pointerManager.createSmartPsiElementPointer(element)
            unresolvedIds += newId
        }
        return replayCached(cached, unresolvedIds)
    }

    private fun replayCached(
        cached: CachedFileResolution,
        unresolvedIds: List<Int>,
    ): Boolean {
        replayedEdges(cached, ids::get, unresolvedIds) { filesByDirectory[it].orEmpty() }.forEach(::edge)
        for (occ in cached.occurrences) {
            occ.toOccurrence(ids::get, unresolvedIds)?.let { occurrences += it }
        }
        cachedResolutions[cached.filePath] = cached
        cachedResolutionsLog += cached.filePath
        return true
    }

    fun snapshot(
        extensionStamp: Long,
        projectRootStamp: Long,
    ): ProjectGraphSnapshot = ProjectGraphSnapshot(extensionStamp, projectRootStamp, HashMap(cachedResolutions))

    /** The graph so far; needs no read action. */
    fun finish(): CallGraphResult {
        val kept = withoutShadowedReferences(edges)
        return CallGraphResult(CallGraph(nodes.toList(), kept, false, projectGraph = true), pointers.toList(), occurrences.toList())
    }
}

/** The live elements behind a cached resolution's pointers: new boundary nodes, and one element per unresolved node. */
internal class ReplayTargets(
    val boundary: List<Pair<CachedBoundaryNode, PsiElement>>,
    val unresolved: List<PsiElement>,
)

/**
 * Resolves the pointers [cached] needs without changing any graph. Skips boundary nodes whose key [isPresent] or
 * repeats an earlier one. Returns null as soon as a needed pointer no longer [resolve]s.
 */
internal fun replayTargets(
    cached: CachedFileResolution,
    isPresent: (NodeKey) -> Boolean,
    resolve: (SmartPsiElementPointer<PsiElement>) -> PsiElement?,
): ReplayTargets? {
    val seen = hashSetOf<NodeKey>()
    val boundary =
        cached.boundaryNodes.mapNotNull { bn ->
            if (isPresent(bn.key) || !seen.add(bn.key)) return@mapNotNull null
            bn to (resolve(bn.pointer) ?: return null)
        }
    val unresolved = cached.unresolvedNodes.map { resolve(it.pointer) ?: return null }
    return ReplayTargets(boundary, unresolved)
}
