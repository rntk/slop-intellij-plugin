package dev.insight.linkedtext

import dev.insight.core.SLASH_RUN
import dev.insight.links.SymbolHints
import dev.insight.links.SymbolMention
import dev.insight.links.SymbolNames
import dev.insight.links.matchSymbolMention
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * The target prefix of a Markdown link that a view's navigator follows itself, such as a canvas card mention
 * (`[card abc](insight-card:abc)`): it resolves as an external link whose URL `LinkedTextNavigator.openUrl` may claim.
 */
internal const val CARD_LINK_PREFIX = "insight-card:"

/** What a clickable link inside a Markdown or plain-text report points to. */
internal enum class ReportTargetKind { FILE, DIRECTORY, EXTERNAL_URL, SYMBOL }

/**
 * One resolved link inside a rendered report.
 * [candidates] holds one project-relative path for an unambiguous target, or several ordered candidates when a bare
 * filename or partial path matches more than one file or directory in the project.
 * A [ReportTargetKind.SYMBOL] link has no candidates yet: its declarations are looked up from [symbol] when it is followed,
 * ranked by [symbolHints].
 */
internal data class ReportLink(
    val id: Int,
    val displayText: String,
    val kind: ReportTargetKind,
    val candidates: List<String> = emptyList(),
    val lines: IntRange? = null,
    val column: Int? = null,
    val contextual: Boolean = false,
    val externalUrl: String? = null,
    val symbol: SymbolMention? = null,
    val symbolHints: SymbolHints? = null,
) {
    val isAmbiguous: Boolean get() = candidates.size > 1
    val primaryPath: String? get() = candidates.firstOrNull()
}

/** One matched span `[start, end)` inside a single text segment, mapped to its [link]. */
internal data class LineLinkMatch(
    val start: Int,
    val end: Int,
    val link: ReportLink,
)

/** Parsed line range (1-based, inclusive) and optional 1-based column from a suffix such as `:L10-L20` or `:42:5`. */
internal data class ParsedLineSpec(
    val lines: IntRange,
    val column: Int? = null,
)

/**
 * Tracks contextual files and directories across headings, list hierarchies, and table rows so relative paths and
 * bare line references (`L42-L50`, `lines 10-20`, `at L151`) bind accurately without bleeding across unrelated entries.
 */
internal class ReportLinkContext(
    private val defaultFile: String? = null,
) {
    private companion object {
        /** Enough history to disambiguate and rank, bounded so long reports keep per-link costs constant. */
        const val MAX_RECENT_FILES = 64
    }

    val sectionDirs: MutableSet<String> = linkedSetOf()
    val sectionFiles: MutableSet<String> = linkedSetOf()

    /** The last [MAX_RECENT_FILES] files resolved unambiguously, oldest first. */
    val recentFiles: LinkedHashSet<String> = linkedSetOf()
    val lineDirs: MutableSet<String> = linkedSetOf()
    private var explicitActiveFiles: List<String> = emptyList()
    val activeFiles: List<String>
        get() = explicitActiveFiles.ifEmpty { listOfNotNull(defaultFile) }

    private val listStack = ArrayDeque<Pair<Int, List<String>>>()

    init {
        seedDefault()
    }

    private fun seedDefault() {
        val file = defaultFile ?: return
        file.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }?.let { sectionDirs += it }
        sectionFiles += file
        if (file !in recentFiles) {
            recentFiles.add(file)
            if (recentFiles.size > MAX_RECENT_FILES) recentFiles.remove(recentFiles.first())
        }
    }

    fun onHeading() {
        explicitActiveFiles = emptyList()
        listStack.clear()
        sectionFiles.clear()
        sectionDirs.clear()
        lineDirs.clear()
        seedDefault()
    }

    fun onRule() {
        explicitActiveFiles = emptyList()
        listStack.clear()
        lineDirs.clear()
        seedDefault()
    }

    fun onListItem(indent: Int) {
        lineDirs.clear()
        while (listStack.isNotEmpty() && listStack.last().first >= indent) {
            listStack.removeLast()
        }
        explicitActiveFiles = listStack.lastOrNull()?.second.orEmpty()
        listStack.addLast(indent to explicitActiveFiles)
    }

    fun onPlainLine() {
        lineDirs.clear()
    }

    fun onBlankLine() {
        lineDirs.clear()
        listStack.clear()
    }

    fun <T> withTableRow(block: () -> T): T {
        val savedFiles = explicitActiveFiles
        val savedLineDirs = lineDirs.toList()
        lineDirs.clear()
        return try {
            block()
        } finally {
            explicitActiveFiles = savedFiles
            lineDirs.clear()
            lineDirs.addAll(savedLineDirs)
        }
    }

    fun recordResolvedFile(
        candidates: List<String>,
        inListItem: Boolean,
    ) {
        if (candidates.isEmpty()) return
        val distinct = candidates.distinct()
        explicitActiveFiles = distinct
        if (distinct.size == 1) {
            val path = distinct.single()
            sectionFiles += path
            recentFiles.remove(path)
            recentFiles.add(path)
            if (recentFiles.size > MAX_RECENT_FILES) recentFiles.remove(recentFiles.first())
        }
        if (inListItem && listStack.isNotEmpty()) {
            val top = listStack.removeLast()
            listStack.addLast(top.first to distinct)
        }
    }

    fun recordResolvedDir(
        candidates: List<String>,
        inHeading: Boolean,
    ) {
        if (candidates.isEmpty()) return
        lineDirs.addAll(candidates)
        if (inHeading || candidates.size == 1) {
            sectionDirs.addAll(candidates)
        }
    }
}

/** One indexed project file or directory entry with optional [absolutePath] for root-preserving resolution. */
internal data class ReportIndexedEntry(
    val path: String,
    val absolutePath: String? = null,
    val inReviewScope: Boolean = false,
)

/**
 * In-memory index of a project's files and directories for smart report link resolution and disambiguation.
 * All paths are stored normalized with forward slashes and without leading/trailing slashes.
 */
internal class ReportProjectIndex private constructor(
    // Keep caller root order (matching codeScopeRoots) so nested modules strip against outer roots first.
    private val normalizedRoots: List<String>,
    val reportFileDir: String?,
    source: Source,
) {
    constructor(
        files: Collection<String> = emptyList(),
        directories: Collection<String> = emptyList(),
        projectRoot: String? = null,
        contentRoots: List<String> = emptyList(),
        reviewScopeFiles: Set<String> = emptySet(),
        reportFileDir: String? = null,
        fileEntries: Collection<ReportIndexedEntry> = emptyList(),
        directoryEntries: Collection<ReportIndexedEntry> = emptyList(),
    ) : this(
        (listOfNotNull(projectRoot) + contentRoots).mapNotNull { normalizeRoot(it) }.distinct(),
        reportFileDir,
        Source.Entries(files, directories, reviewScopeFiles, fileEntries, directoryEntries),
    )

    private sealed interface Source {
        class Entries(
            val files: Collection<String>,
            val directories: Collection<String>,
            val reviewScopeFiles: Set<String>,
            val fileEntries: Collection<ReportIndexedEntry>,
            val directoryEntries: Collection<ReportIndexedEntry>,
        ) : Source

        /**
         * [base]'s entries plus [files] and [dirs] by path with their absolute path if known (normalized, none indexed in
         * [base]), sharing [base]'s tables. The files of [scope] are in the review scope besides those of [base].
         */
        class Overlay(
            val base: ReportProjectIndex,
            val files: Map<String, String?>,
            val dirs: Map<String, String?>,
            val scope: Set<String>,
        ) : Source
    }

    private data class ResolvedEntry(
        val key: String,
        val absolutePath: String?,
        val inReviewScope: Boolean,
    )

    /** The full index this one extends and the files it adds, or null for a full index. */
    private val overlay: Source.Overlay? = source as? Source.Overlay

    private val rootNames: Set<String> =
        normalizedRoots
            .mapNotNull { it.substringAfterLast('/', "").takeIf(String::isNotEmpty) }
            .toSet()

    val reviewScopeFiles: Set<String>

    /** Paths that several roots share, whose entries are indexed under longer, root-qualified keys instead. */
    private val renamedFiles: Set<String>
    private val renamedDirs: Set<String>

    private val exactFiles: Map<String, String>
    private val lowerFiles: Map<String, List<String>>
    private val filesByName: Map<String, List<String>>
    private val lowerFilesByName: Map<String, List<String>>
    private val exactAbsFiles: Map<String, String>
    private val lowerAbsFiles: Map<String, List<String>>
    private val fileAbsByKey: Map<String, String>

    private val exactDirs: Map<String, String>
    private val lowerDirs: Map<String, List<String>>
    private val dirsByName: Map<String, List<String>>
    private val lowerDirsByName: Map<String, List<String>>
    private val exactAbsDirs: Map<String, String>
    private val lowerAbsDirs: Map<String, List<String>>
    private val dirAbsByKey: Map<String, String>

    val fileCount: Int get() = exactFiles.size

    init {
        if (source is Source.Overlay) {
            val base = source.base
            val extras = source.files.keys
            val scope = UnionSet(base.reviewScopeFiles, source.scope)
            reviewScopeFiles = scope
            renamedFiles = base.renamedFiles
            renamedDirs = base.renamedDirs
            val keepFirst = { old: String, _: String -> old }
            val mergeKeys = { old: List<String>, added: List<String> -> (old + added).distinct() }
            val fileOrder = baseCandidateComparator(scope)
            val mergeFiles = { old: List<String>, added: List<String> -> (old + added).sortedWith(fileOrder) }
            exactFiles = UnionMap(base.exactFiles, extras.associateBy { it })
            lowerFiles = UnionMap(base.lowerFiles, extras.groupBy { it.lowercase() }, mergeFiles)
            filesByName = UnionMap(base.filesByName, extras.groupBy { it.substringAfterLast('/') }, mergeFiles)
            lowerFilesByName = UnionMap(base.lowerFilesByName, extras.groupBy { it.substringAfterLast('/').lowercase() }, mergeFiles)
            val fileAbs = absolutePathsByKey(source.files)
            fileAbsByKey = UnionMap(base.fileAbsByKey, fileAbs, keepFirst)
            exactAbsFiles = UnionMap(base.exactAbsFiles, keysByAbsolutePath(fileAbs), keepFirst)
            lowerAbsFiles = UnionMap(base.lowerAbsFiles, fileAbs.keys.groupBy { fileAbs.getValue(it).lowercase() }, mergeKeys)

            val mergeDirs = { old: List<String>, added: List<String> -> (old + added).sortedWith(DIR_ORDER) }
            val newDirs = source.dirs.keys.sortedWith(DIR_ORDER)
            exactDirs = UnionMap(base.exactDirs, newDirs.associateBy { it })
            lowerDirs = UnionMap(base.lowerDirs, newDirs.groupBy { it.lowercase() }, mergeDirs)
            dirsByName = UnionMap(base.dirsByName, newDirs.groupBy { it.substringAfterLast('/') }, mergeDirs)
            lowerDirsByName = UnionMap(base.lowerDirsByName, newDirs.groupBy { it.substringAfterLast('/').lowercase() }, mergeDirs)
            val dirAbs = absolutePathsByKey(source.dirs)
            dirAbsByKey = UnionMap(base.dirAbsByKey, dirAbs, keepFirst)
            exactAbsDirs = UnionMap(base.exactAbsDirs, keysByAbsolutePath(dirAbs), keepFirst)
            lowerAbsDirs = UnionMap(base.lowerAbsDirs, dirAbs.keys.groupBy { dirAbs.getValue(it).lowercase() }, mergeKeys)
        } else {
            source as Source.Entries
            val files = source.files
            val directories = source.directories
            val reviewScopeFiles = source.reviewScopeFiles
            val fileEntries = source.fileEntries
            val directoryEntries = source.directoryEntries
            val rawFiles = mutableListOf<ReportIndexedEntry>()
            val rawDirs = mutableListOf<ReportIndexedEntry>()
            for (entry in fileEntries) {
                rawFiles += entry
            }
            for (raw in files) {
                rawFiles += ReportIndexedEntry(raw, absolutePath = null, inReviewScope = raw in reviewScopeFiles)
            }
            for (entry in rawFiles) {
                val normRel = normalizeRelPath(entry.path) ?: continue
                val normAbs = entry.absolutePath?.let(::normalizeAbsPath)
                var parentRel = normRel.substringBeforeLast('/', "")
                var parentAbs = normAbs?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() }
                while (parentRel.isNotEmpty()) {
                    rawDirs += ReportIndexedEntry(parentRel, parentAbs)
                    parentRel = parentRel.substringBeforeLast('/', "")
                    parentAbs = parentAbs?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() }
                }
            }
            for (entry in directoryEntries) {
                var normRel = normalizeRelPath(entry.path) ?: continue
                var normAbs = entry.absolutePath?.let(::normalizeAbsPath)
                while (normRel.isNotEmpty()) {
                    rawDirs += ReportIndexedEntry(normRel, normAbs)
                    normRel = normRel.substringBeforeLast('/', "")
                    normAbs = normAbs?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() }
                }
            }
            for (raw in directories) {
                var normRel = normalizeRelPath(raw) ?: continue
                while (normRel.isNotEmpty()) {
                    rawDirs += ReportIndexedEntry(normRel, absolutePath = null)
                    normRel = normRel.substringBeforeLast('/', "")
                }
            }

            val sharedFilePaths = HashSet<String>()
            val sharedDirPaths = HashSet<String>()
            val resolvedFiles = disambiguateEntries(rawFiles, sharedFilePaths)
            val resolvedDirsBase = disambiguateEntries(rawDirs, sharedDirPaths)
            val extraRootDirs = mutableListOf<ReportIndexedEntry>()
            val coveredDirAbs = resolvedDirsBase.mapNotNullTo(HashSet()) { it.absolutePath }
            val coveredDirKeys = resolvedDirsBase.mapTo(HashSet()) { it.key }
            for (file in resolvedFiles) {
                var parentKey = file.key.substringBeforeLast('/', "")
                var parentAbs = file.absolutePath?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() }
                while (parentKey.isNotEmpty()) {
                    val absAllowed = parentAbs == null || normalizedRoots.isEmpty() || isWithinNormalizedRoot(parentAbs)
                    if (absAllowed && (parentAbs == null || parentAbs !in coveredDirAbs) && parentKey !in coveredDirKeys) {
                        extraRootDirs += ReportIndexedEntry(parentKey, parentAbs)
                        if (parentAbs != null) coveredDirAbs += parentAbs
                        coveredDirKeys += parentKey
                    }
                    parentKey = parentKey.substringBeforeLast('/', "")
                    parentAbs = parentAbs?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() }
                }
            }
            val resolvedDirs =
                if (extraRootDirs.isEmpty()) {
                    resolvedDirsBase
                } else {
                    resolvedDirsBase + disambiguateEntries(extraRootDirs, sharedDirPaths)
                }
            renamedFiles = sharedFilePaths
            renamedDirs = sharedDirPaths

            val scopeSet = LinkedHashSet<String>()
            for (file in resolvedFiles) {
                if (file.inReviewScope) scopeSet += file.key
            }
            this.reviewScopeFiles = scopeSet

            val sortedFiles = resolvedFiles.map { it.key }.distinct().sortedWith(baseCandidateComparator(scopeSet))
            exactFiles = sortedFiles.associateBy { it }
            lowerFiles = sortedFiles.groupBy { it.lowercase() }
            filesByName = sortedFiles.groupBy { it.substringAfterLast('/') }
            lowerFilesByName = sortedFiles.groupBy { it.substringAfterLast('/').lowercase() }

            val fAbsByKey = LinkedHashMap<String, String>()
            val fExactAbs = LinkedHashMap<String, String>()
            val fLowerAbsList = LinkedHashMap<String, MutableList<String>>()
            for (file in resolvedFiles) {
                val abs = file.absolutePath ?: continue
                fAbsByKey.putIfAbsent(file.key, abs)
                fExactAbs.putIfAbsent(abs, file.key)
                fLowerAbsList.getOrPut(abs.lowercase()) { mutableListOf() }.let { list ->
                    if (file.key !in list) list += file.key
                }
            }
            fileAbsByKey = fAbsByKey
            exactAbsFiles = fExactAbs
            lowerAbsFiles = fLowerAbsList

            val sortedDirs = resolvedDirs.map { it.key }.distinct().sortedWith(DIR_ORDER)
            exactDirs = sortedDirs.associateBy { it }
            lowerDirs = sortedDirs.groupBy { it.lowercase() }
            dirsByName = sortedDirs.groupBy { it.substringAfterLast('/') }
            lowerDirsByName = sortedDirs.groupBy { it.substringAfterLast('/').lowercase() }

            val dAbsByKey = LinkedHashMap<String, String>()
            val dExactAbs = LinkedHashMap<String, String>()
            val dLowerAbsList = LinkedHashMap<String, MutableList<String>>()
            for (dir in resolvedDirs) {
                val abs = dir.absolutePath ?: continue
                dAbsByKey.putIfAbsent(dir.key, abs)
                dExactAbs.putIfAbsent(abs, dir.key)
                dLowerAbsList.getOrPut(abs.lowercase()) { mutableListOf() }.let { list ->
                    if (dir.key !in list) list += dir.key
                }
            }
            dirAbsByKey = dAbsByKey
            exactAbsDirs = dExactAbs
            lowerAbsDirs = dLowerAbsList
        }
    }

    /** Returns the captured absolute path for an indexed file [path], if known. */
    fun absolutePathFor(path: String): String? = fileAbsByKey[path]

    /** Whether [other] indexes the same files, directories, roots and review scope, so every link resolves alike against both. */
    fun sameEntries(other: ReportProjectIndex): Boolean =
        this === other ||
            (
                reportFileDir == other.reportFileDir &&
                    normalizedRoots == other.normalizedRoots &&
                    exactFiles.size == other.exactFiles.size &&
                    exactDirs.size == other.exactDirs.size &&
                    reviewScopeFiles == other.reviewScopeFiles &&
                    exactFiles.keys == other.exactFiles.keys &&
                    fileAbsByKey == other.fileAbsByKey &&
                    exactDirs.keys == other.exactDirs.keys &&
                    dirAbsByKey == other.dirAbsByKey
            )

    /** Returns the captured absolute path for an indexed directory [path], if known. */
    fun absoluteDirPathFor(path: String): String? = dirAbsByKey[path]

    /** Whether [path] (normalized) is already indexed as a file. */
    fun hasExactFile(path: String): Boolean = normalizeRelPath(path)?.let { it in exactFiles } == true

    /**
     * Returns an index containing all existing entries plus any [extraFiles] not already indexed (marked in review scope),
     * or `this` when every normalized extra path is already present. The result shares this index's tables and adds a
     * small overlay, so it costs about the size of [extraFiles] rather than of the project.
     */
    fun withExtraFiles(extraFiles: Collection<String>): ReportProjectIndex {
        val missing = extraFiles.mapNotNull(::normalizeRelPath).distinct().filter { it !in exactFiles }
        if (missing.isEmpty()) return this
        val dirs = LinkedHashMap(overlay?.dirs.orEmpty())
        for (file in missing) {
            var parent = file.substringBeforeLast('/', "")
            while (parent.isNotEmpty() && parent !in exactDirs && parent !in dirs) {
                dirs[parent] = null
                parent = parent.substringBeforeLast('/', "")
            }
        }
        return ReportProjectIndex(
            normalizedRoots,
            reportFileDir,
            Source.Overlay(
                overlay?.base ?: this,
                overlay?.files.orEmpty() + missing.associateWith { null },
                dirs,
                overlay?.scope.orEmpty() + missing,
            ),
        )
    }

    /**
     * This full index as seen by a report in [reportFileDir] of a review of [reviewFiles]: those files are in the review
     * scope, and the ones not indexed here (deleted, ignored, outside the project) are added. The result shares this
     * index's tables. Returns null when a review file's path clashes with another root's entry, which would rename indexed
     * keys and so needs an index built from scratch.
     */
    fun withReviewFiles(
        reviewFiles: Collection<ReportIndexedEntry>,
        reportFileDir: String?,
    ): ReportProjectIndex? {
        if (overlay != null) return null
        val scope = LinkedHashSet<String>()
        val files = LinkedHashMap<String, String?>()
        for (file in reviewFiles) {
            val path = normalizeRelPath(file.path) ?: continue
            val abs = file.absolutePath?.let(::normalizeAbsPath)
            val indexedKey = abs?.let(exactAbsFiles::get)
            if (indexedKey != null) scope += indexedKey
            if (path in renamedFiles) {
                if (indexedKey == null) return null
            } else if (path in exactFiles) {
                if (indexedKey == null) {
                    // Another file of the project's roots at the same relative path.
                    if (abs != null && isWithinNormalizedRoot(abs)) return null
                    scope += path
                }
            } else {
                if (path in files && files[path] != abs) return null
                files[path] = abs
                scope += path
            }
        }
        val dirs = LinkedHashMap<String, String?>()
        for ((path, fileAbs) in files) if (!addParentDirs(path, fileAbs, dirs)) return null
        return ReportProjectIndex(normalizedRoots, reportFileDir, Source.Overlay(this, files, dirs, scope))
    }

    /** Adds the directories above [path] that are not indexed to [dirs]; false when one clashes with another root's directory. */
    private fun addParentDirs(
        path: String,
        absolutePath: String?,
        dirs: MutableMap<String, String?>,
    ): Boolean {
        var dir = path.substringBeforeLast('/', "")
        var abs = absolutePath?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() }
        while (dir.isNotEmpty()) {
            val indexedKey = abs?.let(exactAbsDirs::get)
            val covered =
                when {
                    indexedKey != null && (indexedKey == dir || dir in renamedDirs) -> true
                    dir in renamedDirs -> return false
                    dir in exactDirs -> if (abs == null) true else return false
                    else -> false
                }
            if (!covered) {
                val known = dirs[dir]
                if (known != null && abs != null && known != abs) return false
                dirs[dir] = known ?: abs
            }
            dir = dir.substringBeforeLast('/', "")
            abs = abs?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() }
        }
        return true
    }

    /** Resolves an on-disk [absolutePath] back to its canonical indexed path key. */
    fun pathForAbsolute(absolutePath: String): String? {
        val norm = normalizeAbsPath(absolutePath) ?: return null
        return exactAbsFiles[norm] ?: lowerAbsFiles[norm.lowercase()]?.singleOrNull()
    }

    /** Resolves [rawPath] to matching project-relative file paths, ordered from most likely to least likely. */
    fun resolveFile(
        rawPath: String,
        context: ReportLinkContext,
        allowExtensionlessBare: Boolean = false,
        requireExactCaseForExtensionless: Boolean = false,
    ): List<String> {
        val cleaned = cleanCandidatePath(rawPath) ?: return emptyList()

        if (isAbsolutePath(cleaned)) {
            val (matchedLocalRoot, localHits) =
                resolveAbsolute(
                    cleaned,
                    exactFiles,
                    lowerFiles,
                    exactAbsFiles,
                    lowerAbsFiles,
                    fileAbsByKey,
                )
            if (localHits != null) return disambiguate(localHits, context)
            if (!matchedLocalRoot) {
                resolveForeignAbsoluteSuffix(cleaned, exactFiles, lowerFiles)?.let { return disambiguate(it, context) }
            }
            return emptyList()
        }

        val stripped = stripLeadingDotSegments(cleaned) ?: return emptyList()
        if ('/' !in cleaned) {
            val hasValidExtension =
                '.' in stripped &&
                    stripped.substringBeforeLast('.').isNotEmpty() &&
                    stripped.substringAfterLast('.').isNotEmpty() &&
                    stripped.any { it in 'a'..'z' || it in 'A'..'Z' }
            if (!hasValidExtension) {
                if (!allowExtensionlessBare) return emptyList()
                if (requireExactCaseForExtensionless) {
                    return exactFiles[stripped]?.let { listOf(it) } ?: emptyList()
                }
            }
        }

        if (reportFileDir != null && !cleaned.startsWith("/")) {
            resolveRelativePath(reportFileDir, cleaned)?.let { rel ->
                lookupExactOrLower(rel, exactFiles, lowerFiles)?.let { return disambiguate(it, context) }
            }
        }

        lookupExactOrLower(stripped, exactFiles, lowerFiles)?.let { return disambiguate(it, context) }

        if (stripped.startsWith("a/") || stripped.startsWith("b/")) {
            lookupExactOrLower(stripped.drop(2), exactFiles, lowerFiles)?.let { return disambiguate(it, context) }
        }

        for (dir in context.lineDirs) {
            lookupExactOrLower("$dir/$stripped", exactFiles, lowerFiles)?.let { return disambiguate(it, context) }
            dirAbsByKey[dir]?.let { dirAbs ->
                lookupExactOrLower("$dirAbs/$stripped", exactAbsFiles, lowerAbsFiles)?.let { return disambiguate(it, context) }
            }
        }
        for (dir in context.sectionDirs) {
            lookupExactOrLower("$dir/$stripped", exactFiles, lowerFiles)?.let { return disambiguate(it, context) }
            dirAbsByKey[dir]?.let { dirAbs ->
                lookupExactOrLower("$dirAbs/$stripped", exactAbsFiles, lowerAbsFiles)?.let { return disambiguate(it, context) }
            }
        }

        if ('/' in stripped) {
            val base = stripped.substringAfterLast('/')
            val exactMatches = filesByName[base].orEmpty().filter { it.endsWith("/$stripped") }
            if (exactMatches.isNotEmpty()) return disambiguate(exactMatches, context)
            val lowerMatches = lowerFilesByName[base.lowercase()].orEmpty().filter { it.endsWith("/$stripped", ignoreCase = true) }
            if (lowerMatches.isNotEmpty()) return disambiguate(lowerMatches, context)
            return emptyList()
        }

        val exactByName = filesByName[stripped]
        if (!exactByName.isNullOrEmpty()) return disambiguate(exactByName, context)
        val lowerByName = lowerFilesByName[stripped.lowercase()]
        if (!lowerByName.isNullOrEmpty()) return disambiguate(lowerByName, context)
        return emptyList()
    }

    /** Resolves [rawPath] to matching project-relative directory paths. */
    fun resolveDirectory(
        rawPath: String,
        explicitMarkdownLink: Boolean,
        context: ReportLinkContext,
        allowBareName: Boolean = false,
    ): List<String> {
        val rawNorm = stripFileUri(rawPath).trim().replace('\\', '/')
        val hasSlash = '/' in rawNorm
        if (!explicitMarkdownLink && !allowBareName && !hasSlash) return emptyList()

        val withoutGlob = rawNorm.removeSuffix("/*").trimEnd('/')
        val cleaned = cleanCandidatePath(withoutGlob) ?: return emptyList()
        if (cleaned.isEmpty()) return emptyList()

        if (isAbsolutePath(cleaned)) {
            val (matchedLocalRoot, localHits) =
                resolveAbsolute(
                    cleaned,
                    exactDirs,
                    lowerDirs,
                    exactAbsDirs,
                    lowerAbsDirs,
                    dirAbsByKey,
                )
            if (localHits != null) return disambiguate(localHits, context)
            if (!matchedLocalRoot) {
                resolveForeignAbsoluteSuffix(cleaned, exactDirs, lowerDirs)?.let { return disambiguate(it, context) }
            }
            return emptyList()
        }

        if (reportFileDir != null) {
            resolveRelativePath(reportFileDir, cleaned)?.let { rel ->
                if (rel.isNotEmpty()) lookupExactOrLower(rel, exactDirs, lowerDirs)?.let { return disambiguate(it, context) }
            }
        }

        val stripped = stripLeadingDotSegments(cleaned) ?: return emptyList()
        if (stripped.isEmpty()) return emptyList()

        lookupExactOrLower(stripped, exactDirs, lowerDirs)?.let { return disambiguate(it, context) }

        for (dir in context.lineDirs) {
            lookupExactOrLower("$dir/$stripped", exactDirs, lowerDirs)?.let { return disambiguate(it, context) }
            dirAbsByKey[dir]?.let { dirAbs ->
                lookupExactOrLower("$dirAbs/$stripped", exactAbsDirs, lowerAbsDirs)?.let { return disambiguate(it, context) }
            }
        }
        for (dir in context.sectionDirs) {
            lookupExactOrLower("$dir/$stripped", exactDirs, lowerDirs)?.let { return disambiguate(it, context) }
            dirAbsByKey[dir]?.let { dirAbs ->
                lookupExactOrLower("$dirAbs/$stripped", exactAbsDirs, lowerAbsDirs)?.let { return disambiguate(it, context) }
            }
        }

        val base = stripped.substringAfterLast('/')
        val suffix = if ('/' in stripped) "/$stripped" else "/$base"
        val exactMatches = dirsByName[base].orEmpty().filter { it == stripped || it.endsWith(suffix) }
        if (exactMatches.isNotEmpty()) return disambiguate(exactMatches, context)
        val lowerMatches =
            lowerDirsByName[base.lowercase()].orEmpty().filter {
                it.equals(stripped, ignoreCase = true) ||
                    it.endsWith(suffix, ignoreCase = true)
            }
        if (lowerMatches.isNotEmpty()) return disambiguate(lowerMatches, context)
        return emptyList()
    }

    private fun resolveAbsolute(
        path: String,
        exact: Map<String, String>,
        lower: Map<String, List<String>>,
        exactAbs: Map<String, String>,
        lowerAbs: Map<String, List<String>>,
        keyToAbs: Map<String, String>,
    ): Pair<Boolean, List<String>?> {
        val norm = path.trimEnd('/').ifEmpty { "/" }
        exactAbs[norm]?.let { return true to listOf(it) }
        lowerAbs[norm.lowercase()]?.takeIf { it.isNotEmpty() }?.let { return true to it }

        for (root in normalizedRoots) {
            val prefix = if (root == "/") "/" else "$root/"
            val winDrive = isWindowsDrive(root)
            if (norm.startsWith(prefix, ignoreCase = winDrive)) {
                val rel = norm.substring(prefix.length).trim('/')
                if (rel.isNotEmpty()) {
                    val hits =
                        lookupExactOrLower(rel, exact, lower)
                            ?.filter { key ->
                                val keyAbs = keyToAbs[key]
                                keyAbs == null || keyAbs.equals(norm, ignoreCase = winDrive)
                            }?.takeIf { it.isNotEmpty() }
                    if (hits != null) return true to hits
                }
                return true to null
            }
        }
        return false to null
    }

    private fun resolveForeignAbsoluteSuffix(
        path: String,
        exact: Map<String, String>,
        lower: Map<String, List<String>>,
    ): List<String>? {
        val segments = path.split('/').filter { it.isNotEmpty() && !(it.length == 2 && it[1] == ':' && it[0].isLetter()) }
        if (segments.isEmpty()) return null
        for (start in segments.indices) {
            val count = segments.size - start
            val allowSingle = count == 1 && start > 0 && segments[start - 1] in rootNames
            if (count >= 2 || allowSingle) {
                val suffix = segments.subList(start, segments.size).joinToString("/")
                lookupExactOrLower(suffix, exact, lower)?.let { return it }
            }
        }
        return null
    }

    private fun lookupExactOrLower(
        key: String,
        exact: Map<String, String>,
        lower: Map<String, List<String>>,
    ): List<String>? {
        exact[key]?.let { return listOf(it) }
        return lower[key.lowercase()]?.takeIf { it.isNotEmpty() }
    }

    private fun disambiguate(
        matches: List<String>,
        context: ReportLinkContext,
    ): List<String> {
        if (matches.size <= 1) return matches
        var current = matches.distinct()

        fun narrow(predicate: (String) -> Boolean) {
            val subset = current.filter(predicate)
            if (subset.isNotEmpty()) current = subset
        }
        if (context.lineDirs.isNotEmpty()) narrow { path -> context.lineDirs.any { dir -> matchesDirContext(path, dir) } }
        if (current.size > 1 &&
            context.sectionDirs.isNotEmpty()
        ) {
            narrow { path -> context.sectionDirs.any { dir -> matchesDirContext(path, dir) } }
        }
        if (current.size > 1 && context.sectionFiles.isNotEmpty()) narrow { path -> path in context.sectionFiles }
        if (current.size > 1 && context.recentFiles.isNotEmpty()) narrow { path -> path in context.recentFiles }
        if (current.size > 1 && reviewScopeFiles.isNotEmpty()) narrow { path -> path in reviewScopeFiles }
        return current.sortedWith(baseCandidateComparator(reviewScopeFiles))
    }

    private fun matchesDirContext(
        key: String,
        dirKey: String,
    ): Boolean {
        if (isUnderDir(key, dirKey)) return true
        val dirAbs = dirAbsByKey[dirKey] ?: return false
        val targetAbs = fileAbsByKey[key] ?: dirAbsByKey[key] ?: return false
        return isUnderDir(targetAbs, dirAbs)
    }

    private fun isWithinNormalizedRoot(absPath: String): Boolean =
        normalizedRoots.any { root ->
            if (root == "/") {
                absPath.startsWith("/")
            } else {
                absPath.equals(root, ignoreCase = isWindowsDrive(root)) ||
                    absPath.startsWith("$root/", ignoreCase = isWindowsDrive(root))
            }
        }

    /** Gives every entry a distinct key; paths found under several roots get longer keys and are added to [renamed]. */
    private fun disambiguateEntries(
        entries: List<ReportIndexedEntry>,
        renamed: MutableSet<String>,
    ): List<ResolvedEntry> {
        val grouped = LinkedHashMap<String, LinkedHashMap<String?, Boolean>>()
        for (entry in entries) {
            val rel = normalizeRelPath(entry.path) ?: continue
            val abs = entry.absolutePath?.let(::normalizeAbsPath)
            val byAbs = grouped.getOrPut(rel) { LinkedHashMap() }
            byAbs[abs] = (byAbs[abs] ?: false) || entry.inReviewScope
        }
        for (byAbs in grouped.values) {
            if (null in byAbs && byAbs.size >= 2) {
                val nullScope = byAbs.remove(null) ?: false
                if (nullScope) {
                    for (absKey in byAbs.keys.toList()) {
                        byAbs[absKey] = true
                    }
                }
            }
        }

        val resolved = mutableListOf<ResolvedEntry>()
        val occupiedKeys = LinkedHashSet<String>()
        for ((rel, byAbs) in grouped) {
            if (byAbs.size == 1) {
                val (abs, inScope) = byAbs.entries.single()
                occupiedKeys += rel
                resolved += ResolvedEntry(rel, abs, inScope)
            }
        }
        for ((rel, byAbs) in grouped) {
            if (byAbs.size <= 1) continue
            renamed += rel
            val relSegCount = rel.split('/').size
            val items =
                byAbs.entries.map { (abs, inScope) ->
                    val nonNullAbs = abs.orEmpty()
                    val absSegs = nonNullAbs.trimStart('/').split('/').filter { it.isNotEmpty() }
                    val rootSegs = if (absSegs.size > relSegCount) absSegs.dropLast(relSegCount) else absSegs.dropLast(1)
                    Triple(abs, inScope, rootSegs)
                }
            val maxPrefix = items.maxOfOrNull { it.third.size } ?: 0
            var chosen: List<String>? = null
            for (k in 1..maxPrefix) {
                val candidates =
                    items.map { (_, _, rootSegs) ->
                        val prefix = if (k >= rootSegs.size) rootSegs else rootSegs.subList(rootSegs.size - k, rootSegs.size)
                        if (prefix.isEmpty()) rel else "${prefix.joinToString("/")}/$rel"
                    }
                if (candidates.distinct().size == candidates.size && candidates.none { it in occupiedKeys }) {
                    chosen = candidates
                    break
                }
            }
            val finalKeys =
                chosen ?: items.mapIndexed { idx, (abs, _, _) ->
                    val fallback = abs?.trimStart('/')?.takeIf { it.isNotEmpty() && it !in occupiedKeys }
                    fallback ?: "root-${idx + 1}/$rel"
                }
            items.forEachIndexed { idx, (abs, inScope, _) ->
                val key = finalKeys[idx]
                occupiedKeys += key
                resolved += ResolvedEntry(key, abs, inScope)
            }
        }
        return resolved
    }

    companion object {
        private val WINDOWS_DRIVE = Regex("^[A-Za-z]:(/|$)")
        private val PERCENT_HEX = Regex("%([0-9A-Fa-f]{2})")
        private val INVALID_PERCENT = Regex("%(?![0-9A-Fa-f]{2})")

        private fun isWindowsDrive(path: String): Boolean = WINDOWS_DRIVE.containsMatchIn(path)

        private fun isAbsolutePath(path: String): Boolean = path.startsWith("/") || isWindowsDrive(path)

        private fun isUnderDir(
            path: String,
            dir: String,
        ): Boolean = path == dir || path.startsWith("$dir/")

        private fun baseCandidateComparator(scopeFiles: Set<String>): Comparator<String> =
            compareBy<String>({ it !in scopeFiles }, { it.length }, { it })

        private fun absolutePathsByKey(entries: Map<String, String?>): Map<String, String> =
            LinkedHashMap<String, String>().apply { for ((key, abs) in entries) if (abs != null) put(key, abs) }

        private fun keysByAbsolutePath(absByKey: Map<String, String>): Map<String, String> =
            LinkedHashMap<String, String>().apply { for ((key, abs) in absByKey) putIfAbsent(abs, key) }

        /** Directory candidates, shortest first. */
        private val DIR_ORDER: Comparator<String> = compareBy<String> { it.length }.thenBy { it }

        private fun normalizeRoot(root: String): String? {
            val cleaned = root.trim().replace('\\', '/').replace(SLASH_RUN, "/")
            if (cleaned.isEmpty()) return null
            return if (cleaned == "/") "/" else cleaned.trimEnd('/')
        }

        internal fun normalizeAbsPath(raw: String): String? = normalizeRoot(raw)

        private fun normalizeRelPath(raw: String): String? {
            val cleaned =
                raw
                    .trim()
                    .replace('\\', '/')
                    .replace(SLASH_RUN, "/")
                    .removePrefix("./")
                    .trim('/')
            return cleaned.takeIf { it.isNotEmpty() && it != "." }
        }

        /** Decodes UTF-8 `%XX` sequences while preserving literal `+` and malformed `%` sequences. */
        fun decodePercentEncoded(raw: String): String {
            if (!PERCENT_HEX.containsMatchIn(raw)) return raw
            val safe = raw.replace("+", "%2B").replace(INVALID_PERCENT, "%25")
            return runCatching { URLDecoder.decode(safe, StandardCharsets.UTF_8) }.getOrDefault(raw)
        }

        /** Strips `file://` scheme (including `file:///C:/...` -> `C:/...`) and percent-decodes valid UTF-8 sequences. */
        fun stripFileUri(raw: String): String {
            if (!raw.startsWith("file://", ignoreCase = true)) return raw
            var rest = raw.substring("file://".length)
            if (rest.startsWith("localhost/", ignoreCase = true)) {
                rest = rest.substring("localhost".length)
            }
            if (rest.length >= 4 && rest[0] == '/' && rest[1].isLetter() && rest[2] == ':' && rest[3] == '/') {
                rest = rest.substring(1)
            }
            return decodePercentEncoded(rest)
        }

        /** Resolves [relative] against [baseDir] (both forward-slash project-relative), returning null if `..` escapes root. */
        fun resolveRelativePath(
            baseDir: String,
            relative: String,
        ): String? {
            val stack = ArrayDeque<String>()
            if (baseDir.isNotEmpty()) {
                for (part in baseDir.split('/')) {
                    if (part.isNotEmpty() && part != ".") stack.addLast(part)
                }
            }
            for (part in relative.replace('\\', '/').split('/')) {
                when (part) {
                    "", "." -> Unit
                    ".." -> if (stack.isEmpty()) return null else stack.removeLast()
                    else -> stack.addLast(part)
                }
            }
            return stack.joinToString("/")
        }

        private fun cleanCandidatePath(raw: String): String? {
            var s = stripFileUri(raw.trim()).replace('\\', '/').replace(SLASH_RUN, "/")
            if (s.isEmpty() || s == "." || s == "..") return null
            if (!isAbsolutePath(s) && s.startsWith("./")) s = s.removePrefix("./")
            return s.trimEnd('/').takeIf { it.isNotEmpty() }
        }

        private fun stripLeadingDotSegments(path: String): String? {
            var s = path
            while (s.startsWith("./") || s.startsWith("../")) {
                s = if (s.startsWith("./")) s.removePrefix("./") else s.removePrefix("../")
            }
            return s.trim('/').takeIf { it.isNotEmpty() }
        }
    }
}

/**
 * Collects [ReportLink]s while scanning text segments and markdown link targets against a [ReportProjectIndex].
 */
internal class ReportLinkCollector(
    private val index: ReportProjectIndex,
    val context: ReportLinkContext = ReportLinkContext(),
    private val symbols: SymbolNames = SymbolNames.NONE,
) {
    private val collected = mutableListOf<ReportLink>()
    val links: List<ReportLink> get() = collected

    private fun register(linkBuilder: (Int) -> ReportLink): ReportLink {
        val link = linkBuilder(collected.size)
        collected += link
        return link
    }

    /** Resolves an explicit Markdown `[label](target)` link, returning null if it points to neither a project entry nor HTTP(S). */
    fun resolveMarkdownTarget(
        target: String,
        label: String,
        inHeading: Boolean = false,
        inListItem: Boolean = false,
    ): ReportLink? {
        val trimmed = target.trim().removeSurrounding("<", ">")
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("mailto:", ignoreCase = true)) return null
        if (HTTP_URL_START.containsMatchIn(trimmed)) {
            return register { id ->
                ReportLink(id, label, ReportTargetKind.EXTERNAL_URL, externalUrl = trimmed)
            }
        }
        if (trimmed.startsWith(CARD_LINK_PREFIX)) {
            return register { id -> ReportLink(id, label, ReportTargetKind.EXTERNAL_URL, externalUrl = trimmed) }
        }
        val (pathPart, spec) = splitTargetAndLineSpec(trimmed)
        val parsedSpec = spec?.let(::parseLineSpec)
        val isFileUri = pathPart.startsWith("file://", ignoreCase = true)
        val strippedPath = ReportProjectIndex.stripFileUri(pathPart)
        val decodedPath = if (isFileUri) strippedPath else ReportProjectIndex.decodePercentEncoded(strippedPath)
        val pathCandidates = if (decodedPath != strippedPath) listOf(decodedPath, strippedPath) else listOf(decodedPath)
        val prefersDir =
            decodedPath.endsWith("/") ||
                decodedPath.endsWith("/*") ||
                strippedPath.endsWith("/") ||
                strippedPath.endsWith("/*")
        if (prefersDir && parsedSpec == null) {
            for (candidate in pathCandidates) {
                val dirs = index.resolveDirectory(candidate, explicitMarkdownLink = true, context)
                if (dirs.isNotEmpty()) {
                    context.recordResolvedDir(dirs, inHeading)
                    return register { id -> ReportLink(id, label, ReportTargetKind.DIRECTORY, dirs) }
                }
            }
        }
        for (candidate in pathCandidates) {
            val files = index.resolveFile(candidate, context, allowExtensionlessBare = true)
            if (files.isNotEmpty()) {
                context.recordResolvedFile(files, inListItem)
                return register { id ->
                    ReportLink(id, label, ReportTargetKind.FILE, files, parsedSpec?.lines, parsedSpec?.column)
                }
            }
        }
        if (parsedSpec == null) {
            for (candidate in pathCandidates) {
                val dirs = index.resolveDirectory(candidate, explicitMarkdownLink = true, context)
                if (dirs.isNotEmpty()) {
                    context.recordResolvedDir(dirs, inHeading)
                    return register { id -> ReportLink(id, label, ReportTargetKind.DIRECTORY, dirs) }
                }
            }
        }
        return null
    }

    /**
     * Scans a plain or backticked text [segment] left-to-right for external URLs, project files/directories (with optional
     * line/column specs and comma-separated continuation ranges), and contextual `L...` / `line ...` references.
     */
    fun scanSegment(
        segment: String,
        inBackticks: Boolean,
        allowContextualLines: Boolean,
        inHeading: Boolean = false,
        inListItem: Boolean = false,
    ): List<LineLinkMatch> {
        if (segment.isEmpty()) return emptyList()
        val matches = mutableListOf<LineLinkMatch>()
        var cursor = 0

        while (cursor < segment.length) {
            if (!inBackticks) {
                val urlMatch = HTTP_URL_PREFIX.matchAt(segment, cursor)
                if (urlMatch != null) {
                    val trimmedUrl = trimTrailingPunctuation(urlMatch.value)
                    val end = cursor + trimmedUrl.length
                    val link =
                        register { id ->
                            ReportLink(id, trimmedUrl, ReportTargetKind.EXTERNAL_URL, externalUrl = trimmedUrl)
                        }
                    matches += LineLinkMatch(cursor, end, link)
                    cursor = end
                    continue
                }
            }

            val tokenMatch = tryMatchPathToken(segment, cursor)
            if (tokenMatch != null) {
                val resolved =
                    resolvePathCandidate(
                        segment,
                        tokenMatch.start,
                        tokenMatch.rawToken,
                        tokenMatch.end,
                        inBackticks,
                        inHeading,
                        inListItem,
                    )
                if (resolved.isNotEmpty()) {
                    matches.addAll(resolved)
                    cursor = resolved.last().end
                    continue
                }
                val nextPos =
                    (if (allowContextualLines) tryEmitContextualLine(segment, cursor, matches) else null)
                        ?: tryEmitSymbol(segment, cursor, inBackticks, matches)
                cursor = nextPos ?: tokenMatch.end
                continue
            }

            val nextPos =
                (if (allowContextualLines) tryEmitContextualLine(segment, cursor, matches) else null)
                    ?: tryEmitSymbol(segment, cursor, inBackticks, matches)
            cursor = nextPos ?: (cursor + 1)
        }

        return matches
    }

    private data class RawPathToken(
        val start: Int,
        val end: Int,
        val rawToken: String,
    )

    private fun tryMatchPathToken(
        segment: String,
        pos: Int,
    ): RawPathToken? {
        if (pos > 0 && segment[pos - 1] in PATH_LEFT_FORBIDDEN) {
            // Allow `./` or `../` only if not glued onto a word character.
            return null
        }
        val fileUri = FILE_URI_TOKEN.matchAt(segment, pos)
        if (fileUri != null) {
            return RawPathToken(pos, fileUri.range.last + 1, fileUri.value)
        }
        val m = PATH_TOKEN.matchAt(segment, pos) ?: return null
        val token = m.value
        if (token.isEmpty()) return null
        val first = token[0]
        if (!first.isLetterOrDigit() && first != '.' && first != '/' && first != '\\' && first != '~') return null
        return RawPathToken(pos, m.range.last + 1, token)
    }

    private fun resolvePathCandidate(
        segment: String,
        tokenStart: Int,
        rawToken: String,
        rawTokenEnd: Int,
        inBackticks: Boolean,
        inHeading: Boolean,
        inListItem: Boolean,
    ): List<LineLinkMatch> {
        // First inspect an attached line spec right after rawToken (before trimming trailing punctuation).
        val attached = matchAttachedLineSpec(segment, rawTokenEnd)
        val tokenToResolve: String
        val pathEnd: Int
        val parsedSpec: ParsedLineSpec?
        if (attached != null) {
            tokenToResolve = rawToken
            pathEnd = attached.end
            parsedSpec = attached.spec
        } else {
            val trimmed = trimTrailingPunctuation(rawToken)
            if (trimmed.isEmpty()) return emptyList()
            val trimmedEnd = tokenStart + trimmed.length
            // Re-check tight-paren or colon line spec if trimming exposed one (rare), or keep null.
            val postTrimSpec = if (trimmedEnd < rawTokenEnd) null else matchAttachedLineSpec(segment, trimmedEnd)
            tokenToResolve = trimmed
            pathEnd = postTrimSpec?.end ?: trimmedEnd
            parsedSpec = postTrimSpec?.spec
        }

        // Reject if immediately followed by an identifier character or call parens (unless a line spec consumed it).
        if (parsedSpec == null &&
            pathEnd < segment.length &&
            (segment[pathEnd].isLetterOrDigit() || segment[pathEnd] == '_' || segment[pathEnd] == '(')
        ) {
            return emptyList()
        }

        val prefersDir = tokenToResolve.endsWith("/") || tokenToResolve.endsWith("\\") || tokenToResolve.endsWith("/*")
        if (prefersDir && parsedSpec == null) {
            val dirs =
                index.resolveDirectory(
                    tokenToResolve,
                    explicitMarkdownLink = false,
                    context,
                    allowBareName =
                        inHeading && inBackticks,
                )
            if (dirs.isNotEmpty()) {
                context.recordResolvedDir(dirs, inHeading)
                val link = register { id -> ReportLink(id, segment.substring(tokenStart, pathEnd), ReportTargetKind.DIRECTORY, dirs) }
                return listOf(LineLinkMatch(tokenStart, pathEnd, link))
            }
            return emptyList()
        }

        val files =
            index.resolveFile(
                tokenToResolve,
                context,
                allowExtensionlessBare = inBackticks && '/' !in tokenToResolve,
                requireExactCaseForExtensionless = true,
            )
        if (files.isNotEmpty()) {
            context.recordResolvedFile(files, inListItem)
            val results = mutableListOf<LineLinkMatch>()
            val primaryDisplay = segment.substring(tokenStart, pathEnd)
            val primaryLink =
                register { id ->
                    ReportLink(id, primaryDisplay, ReportTargetKind.FILE, files, parsedSpec?.lines, parsedSpec?.column)
                }
            results += LineLinkMatch(tokenStart, pathEnd, primaryLink)

            if (parsedSpec != null) {
                var pos = pathEnd
                while (true) {
                    val cont = CONTINUATION_RANGE.matchAt(segment, pos) ?: break
                    val rangeGroup = cont.groups[1] ?: break
                    val startLine = cont.groupValues[2].toIntOrNull() ?: break
                    val endLine = cont.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: startLine
                    if (startLine !in 1..MAX_LINE_NUMBER || endLine !in 1..MAX_LINE_NUMBER) break
                    val range = minOf(startLine, endLine)..maxOf(startLine, endLine)
                    val spanStart = rangeGroup.range.first
                    val spanEnd = cont.range.last + 1
                    val link =
                        register { id ->
                            ReportLink(id, segment.substring(spanStart, spanEnd), ReportTargetKind.FILE, files, range)
                        }
                    results += LineLinkMatch(spanStart, spanEnd, link)
                    pos = spanEnd
                }
            }
            return results
        }

        if (parsedSpec == null) {
            val dirs =
                index.resolveDirectory(
                    tokenToResolve,
                    explicitMarkdownLink = false,
                    context,
                    allowBareName =
                        inHeading && inBackticks,
                )
            if (dirs.isNotEmpty()) {
                context.recordResolvedDir(dirs, inHeading)
                val link = register { id -> ReportLink(id, segment.substring(tokenStart, pathEnd), ReportTargetKind.DIRECTORY, dirs) }
                return listOf(LineLinkMatch(tokenStart, pathEnd, link))
            }
        }
        return emptyList()
    }

    private fun tryEmitContextualLine(
        segment: String,
        pos: Int,
        matches: MutableList<LineLinkMatch>,
    ): Int? {
        val active = context.activeFiles
        if (active.isEmpty()) return null
        val ctxMatch = tryMatchContextualLine(segment, pos) ?: return null
        val link =
            register { id ->
                ReportLink(
                    id = id,
                    displayText = ctxMatch.displayText,
                    kind = ReportTargetKind.FILE,
                    candidates = active,
                    lines = ctxMatch.lines,
                    contextual = true,
                )
            }
        matches += LineLinkMatch(ctxMatch.start, ctxMatch.end, link)
        return ctxMatch.end
    }

    /** Links a declared code name at [pos], carrying the files the report referred to so far for ranking its declarations. */
    private fun tryEmitSymbol(
        segment: String,
        pos: Int,
        inCode: Boolean,
        matches: MutableList<LineLinkMatch>,
    ): Int? {
        val mention = matchSymbolMention(segment, pos, symbols, inCode) ?: return null
        val files =
            (context.activeFiles.asSequence() + context.recentFiles.toList().asReversed() + context.sectionFiles)
                .distinct()
                .take(MAX_SYMBOL_HINT_FILES)
                .toList()
        val hints = SymbolHints(files, index.reviewScopeFiles)
        val link =
            register { id ->
                ReportLink(
                    id,
                    segment.substring(mention.start, mention.end),
                    ReportTargetKind.SYMBOL,
                    symbol = mention,
                    symbolHints = hints,
                )
            }
        matches += LineLinkMatch(mention.start, mention.end, link)
        return mention.end
    }

    private data class AttachedSpecMatch(
        val end: Int,
        val spec: ParsedLineSpec,
    )

    private fun matchAttachedLineSpec(
        segment: String,
        pos: Int,
    ): AttachedSpecMatch? {
        if (pos >= segment.length) return null
        val c = segment[pos]
        if (c == ':' || c == '#') {
            val m = COLON_OR_HASH_SPEC.matchAt(segment, pos) ?: return null
            val parsed = parseLineSpec(m.value) ?: return null
            return AttachedSpecMatch(m.range.last + 1, parsed)
        }
        if (c == '(') {
            val m = PAREN_SPEC.matchAt(segment, pos) ?: return null
            val parsed = parseLineSpec(m.value) ?: return null
            return AttachedSpecMatch(m.range.last + 1, parsed)
        }
        return null
    }

    private data class ContextualMatch(
        val start: Int,
        val end: Int,
        val displayText: String,
        val lines: IntRange,
    )

    private fun tryMatchContextualLine(
        segment: String,
        pos: Int,
    ): ContextualMatch? {
        if (pos > 0 && segment[pos - 1] in CONTEXTUAL_LEFT_FORBIDDEN) return null
        val lMatch = CONTEXTUAL_L_REF.matchAt(segment, pos)
        if (lMatch != null) {
            val startLine = lMatch.groupValues[1].toIntOrNull() ?: return null
            val endLine = lMatch.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: startLine
            if (startLine !in 1..MAX_LINE_NUMBER || endLine !in 1..MAX_LINE_NUMBER) return null
            val end = lMatch.range.last + 1
            return ContextualMatch(pos, end, lMatch.value, minOf(startLine, endLine)..maxOf(startLine, endLine))
        }
        if (pos > 0 && (segment[pos - 1].isLetterOrDigit() || segment[pos - 1] == '_')) return null
        val wordMatch = CONTEXTUAL_WORD_REF.matchAt(segment, pos)
        if (wordMatch != null) {
            val startLine = wordMatch.groupValues[1].toIntOrNull() ?: return null
            val endLine = wordMatch.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: startLine
            if (startLine !in 1..MAX_LINE_NUMBER || endLine !in 1..MAX_LINE_NUMBER) return null
            val end = wordMatch.range.last + 1
            return ContextualMatch(pos, end, wordMatch.value, minOf(startLine, endLine)..maxOf(startLine, endLine))
        }
        return null
    }

    companion object {
        private const val MAX_LINE_NUMBER = 1_000_000

        /** Files carried to a symbol link for ranking; ranking only weighs the most recent ones. */
        private const val MAX_SYMBOL_HINT_FILES = 24
        private val PATH_LEFT_FORBIDDEN = (('a'..'z') + ('A'..'Z') + ('0'..'9') + listOf('_', '$', '@')).toSet()
        private val CONTEXTUAL_LEFT_FORBIDDEN = (('a'..'z') + ('A'..'Z') + ('0'..'9') + listOf('_', ':', '#', '/')).toSet()
        private val TRAILING_PUNCTUATION = setOf('.', ',', ';', ':', '!', '?', '\'', '"')

        private val HTTP_URL_START = Regex("^https?://", RegexOption.IGNORE_CASE)
        private val HTTP_URL_PREFIX = Regex("https?://[^\\s<>()\\[\\]\"'`]+", RegexOption.IGNORE_CASE)
        private val FILE_URI_TOKEN = Regex("file://(?:/+[A-Za-z]:)?[^\\s<>()\\[\\]\"'`:#]+", RegexOption.IGNORE_CASE)
        private val PATH_TOKEN = Regex("(?:[A-Za-z]:[/\\\\])?[A-Za-z0-9_.\\-/\\\\~]+")
        private val COLON_OR_HASH_SPEC =
            Regex(
                "(?::L?\\d{1,6}(?::\\d{1,6})?(?:\\s*[-–]\\s*L?\\d{1,6}(?::\\d{1,6})?)?|#L\\d{1,6}(?:C\\d{1,6})?(?:-L?\\d{1,6}(?:C\\d{1,6})?)?)(?![A-Za-z0-9_])",
            )
        private val PAREN_SPEC = Regex("\\(\\d{1,6}(?:,\\s*\\d{1,6}|\\s*[-–]\\s*\\d{1,6})?\\)(?![A-Za-z0-9_])")
        private val CONTINUATION_RANGE = Regex(",\\s*(L?(\\d{1,6})(?:\\s*[-–]\\s*L?(\\d{1,6}))?)(?![A-Za-z0-9_])")

        private val CONTEXTUAL_L_REF = Regex("L(\\d{1,6})(?:\\s*[-–]\\s*L?(\\d{1,6}))?(?![A-Za-z0-9_])")
        private val CONTEXTUAL_WORD_REF = Regex("[Ll]ines?\\s+(\\d{1,6})(?:\\s*(?:[-–]|to|through)\\s*(\\d{1,6}))?(?![A-Za-z0-9_])")

        private val SPEC_COLON_OR_HASH =
            Regex(
                "^[:#]L?(\\d{1,6})(?:[:C](\\d{1,6}))?(?:\\s*[-–]\\s*L?(\\d{1,6})(?:[:C](\\d{1,6}))?)?$",
            )
        private val SPEC_PAREN = Regex("^\\((\\d{1,6})(?:,\\s*(\\d{1,6})|\\s*[-–]\\s*(\\d{1,6}))?\\)$")
        private val TARGET_TRAILING_SPEC =
            Regex("(#L\\d{1,6}(?:C\\d{1,6})?(?:-L?\\d{1,6}(?:C\\d{1,6})?)?|:L?\\d{1,6}(?::\\d{1,6})?(?:-L?\\d{1,6}(?::\\d{1,6})?)?)$")

        /** Parses line specifications such as `:L256-L337`, `:42:10`, `#L42-L58`, or `(42, 10)`. */
        fun parseLineSpec(raw: String): ParsedLineSpec? {
            val s = raw.trim()
            SPEC_COLON_OR_HASH.matchEntire(s)?.let { m ->
                val l1 = m.groupValues[1].toIntOrNull() ?: return null
                val c1 = m.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull()
                val l2 = m.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: l1
                if (l1 !in 1..MAX_LINE_NUMBER || l2 !in 1..MAX_LINE_NUMBER) return null
                return ParsedLineSpec(minOf(l1, l2)..maxOf(l1, l2), c1?.takeIf { it in 1..MAX_LINE_NUMBER })
            }
            SPEC_PAREN.matchEntire(s)?.let { m ->
                val l1 = m.groupValues[1].toIntOrNull() ?: return null
                val col = m.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull()
                val l2 = m.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: l1
                if (l1 !in 1..MAX_LINE_NUMBER || l2 !in 1..MAX_LINE_NUMBER) return null
                return ParsedLineSpec(minOf(l1, l2)..maxOf(l1, l2), col?.takeIf { it in 1..MAX_LINE_NUMBER })
            }
            return null
        }

        private fun splitTargetAndLineSpec(target: String): Pair<String, String?> {
            val m = TARGET_TRAILING_SPEC.find(target) ?: return target to null
            val pathPart = target.substring(0, m.range.first)
            if (pathPart.isEmpty()) return target to null
            return pathPart to m.value
        }

        private fun trimTrailingPunctuation(token: String): String {
            var end = token.length
            while (end > 0 && token[end - 1] in TRAILING_PUNCTUATION) {
                end--
            }
            return token.substring(0, end)
        }
    }
}

/**
 * Read-only view of [base] with [extra] entries added, without copying [base]. A key in both maps to [merge] of the two
 * values, or to the [extra] value without [merge]. Lookups cost what [base]'s do; iterating builds the union once.
 */
private class UnionMap<V : Any>(
    private val base: Map<String, V>,
    private val extra: Map<String, V>,
    private val merge: ((V, V) -> V)? = null,
) : AbstractMap<String, V>() {
    override val entries: Set<Map.Entry<String, V>> by lazy {
        LinkedHashMap(base).apply { for ((key, value) in extra) put(key, this@UnionMap[key] ?: value) }.entries
    }

    override val size: Int get() = base.size + extra.keys.count { it !in base }

    override fun containsKey(key: String): Boolean = key in extra || key in base

    override fun get(key: String): V? {
        val added = extra[key] ?: return base[key]
        val old = base[key] ?: return added
        return merge?.invoke(old, added) ?: added
    }
}

/** Read-only view of [base] plus [extra], without copying [base]. */
private class UnionSet(
    private val base: Set<String>,
    private val extra: Set<String>,
) : AbstractSet<String>() {
    override val size: Int get() = base.size + extra.count { it !in base }

    override fun contains(element: String): Boolean = element in extra || element in base

    override fun iterator(): Iterator<String> = (base.asSequence() + extra.asSequence().filter { it !in base }).iterator()
}
