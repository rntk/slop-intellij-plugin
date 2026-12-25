package dev.insight.links

import com.intellij.navigation.ChooseByNameContributor
import com.intellij.navigation.ChooseByNameContributorEx
import com.intellij.navigation.NavigationItem
import com.intellij.navigation.PsiElementNavigationItem
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.stubs.StubIndex
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.util.indexing.FindSymbolParameters
import com.intellij.util.indexing.IdFilter
import dev.insight.core.ProjectPaths
import dev.insight.graph.declarationKind
import dev.insight.graph.declarationSource

/**
 * The project's declarations as the IDE's Go to Class and Go to Symbol find them, so mentions link in every language the IDE
 * indexes. [names] is the cheap set that decides what links; [find] looks up the declarations of one name when a link is followed.
 */
object ProjectSymbols {
    /**
     * Names declared in project sources, cached until declarations or project roots change. Empty while the project is indexing,
     * or once it is closed: a project service first requested then fails, and the platform fails every later request for it.
     */
    suspend fun names(project: Project): SymbolNames =
        smartReadAction(project) { if (project.isDisposed) SymbolNames.NONE else namesNow(project) }

    /**
     * [names] inside a read action in smart mode. Without [filter], indexes offer every name they hold, libraries and the JDK
     * included; [SymbolIdFilter] supplies the default. Collecting the names again
     * after an edit that declared nothing new returns the same instance, so callers can tell a change by identity.
     */
    internal fun namesNow(
        project: Project,
        filter: IdFilter? = project.service<SymbolIdFilter>().projectFilter(project),
    ): SymbolNames =
        CachedValuesManager.getManager(project).getCachedValue(project) {
            val names = project.service<ProjectSymbolNames>().stableNames(collectNames(project, filter))
            CachedValueProvider.Result.create(names, *namesDependencies(project))
        }

    /**
     * What [namesNow] is recomputed after. The stub index changes when a file's declarations do, not on edits inside function
     * bodies, so typing in code no longer re-collects every name in the project; the global PSI counter would. Root changes
     * alter which files the [SymbolIdFilter] admits. Contributors backed by other indexes catch up on the next of these changes.
     */
    internal fun namesDependencies(project: Project): Array<Any> =
        arrayOf(StubIndex.getInstance().getStubIndexModificationTracker(project), ProjectRootManager.getInstance(project))

    /**
     * Declarations named [name] in project sources, unordered and at most [limit]. The limit only bounds the scan; callers
     * rank the result with [rankSymbolCandidates], which keeps the most likely [MAX_LISTED_CANDIDATES].
     */
    suspend fun find(
        project: Project,
        name: String,
        limit: Int = MAX_CANDIDATES,
    ): List<SymbolCandidate> = smartReadAction(project) { if (project.isDisposed) emptyList() else findNow(project, name, limit) }

    /** [find] inside a read action in smart mode. */
    internal fun findNow(
        project: Project,
        name: String,
        limit: Int = MAX_CANDIDATES,
    ): List<SymbolCandidate> {
        val scope = GlobalSearchScope.projectScope(project)
        val found = LinkedHashMap<SymbolCandidate.Identity, SymbolCandidate>()
        val process = { item: NavigationItem ->
            ProgressManager.checkCanceled()
            candidate(project, item, name)?.let { found.putIfAbsent(it.identity, it) }
            found.size < limit
        }
        for (contributor in contributors()) {
            if (found.size >= limit) break
            if (contributor is ChooseByNameContributorEx) {
                contributor.processElementsWithName(name, { process(it) }, FindSymbolParameters.wrap(name, scope))
            } else {
                for (item in contributor.getItemsByName(name, name, project, false)) if (!process(item)) break
            }
        }
        return found.values.toList()
    }

    private fun collectNames(
        project: Project,
        filter: IdFilter?,
    ): NameHashes {
        val scope = GlobalSearchScope.projectScope(project)
        val names = NameHashes.Builder()
        val seen = HashSet<ChooseByNameContributor>()
        for (point in contributorPoints) {
            point.processWithPluginDescriptor { contributor, plugin ->
                if (!seen.add(contributor)) return@processWithPluginDescriptor
                if (contributor is ChooseByNameContributorEx) {
                    // Rust's navigation contributors expect a null IdFilter and use the search scope directly.
                    val contributorFilter = if (plugin.pluginId == RUST_PLUGIN_ID) null else filter
                    contributor.processNames({
                        ProgressManager.checkCanceled()
                        names += it
                        true
                    }, scope, contributorFilter)
                } else {
                    for (name in contributor.getNames(project, false)) names += name
                }
            }
        }
        return names.build()
    }

    private val contributorPoints = listOf(ChooseByNameContributor.CLASS_EP_NAME, ChooseByNameContributor.SYMBOL_EP_NAME)
    private val RUST_PLUGIN_ID = PluginId.getId("com.jetbrains.rust")

    private fun contributors(): List<ChooseByNameContributor> = contributorPoints.flatMap { it.extensionList }.distinct()

    private fun candidate(
        project: Project,
        item: NavigationItem,
        name: String,
    ): SymbolCandidate? {
        val raw = (item as? PsiElement) ?: (item as? PsiElementNavigationItem)?.targetElement ?: return null
        val element = declarationSource(raw).takeIf { it.isValid } ?: return null
        if (element is PsiFile) return null
        val file = element.containingFile ?: return null
        val virtual = file.virtualFile ?: return null
        if (!ProjectFileIndex.getInstance(project).isInContent(virtual)) return null
        // Lines come from the PSI text the offsets refer to, so no Document is loaded per candidate. Ranking dedupes on the line
        // and breaks ties on it, so it is computed before ranking.
        val text = file.viewProvider.contents
        val offset = element.textOffset.coerceIn(0, text.length)
        val line = StringUtil.offsetToLineNumber(text, offset).coerceAtLeast(0)
        var lineStart = offset
        while (lineStart > 0 && text[lineStart - 1] != '\n') lineStart--
        val column = offset - lineStart
        val presentation = item.presentation ?: (element as? NavigationItem)?.presentation
        val container =
            presentation
                ?.locationString
                ?.trim()
                ?.removeSurrounding("(", ")")
                ?.removePrefix("in ")
                ?.takeIf { it.isNotBlank() }
        val path = ProjectPaths.relative(project, virtual.path)
        return SymbolCandidate(
            name = (element as? PsiNamedElement)?.name ?: item.name ?: name,
            kind = declarationKind(element),
            container = container,
            path = path,
            absolutePath = virtual.path,
            line = line + 1,
            column = column + 1,
        )
    }

    private const val MAX_CANDIDATES = 2_000
}

/**
 * Keeps name identity across PSI invalidations for the lifetime of the plugin in this project. Only 64-bit hashes of the
 * names are held, 8 bytes per name instead of a `HashSet<String>`; a collision only makes a mention link to nothing.
 */
@Service(Service.Level.PROJECT)
internal class ProjectSymbolNames {
    private var lastNames: Pair<NameHashes, SymbolNames>? = null

    @Synchronized
    fun stableNames(names: NameHashes): SymbolNames {
        lastNames?.takeIf { it.first == names }?.let { return it.second }
        val next = if (names.isEmpty()) SymbolNames.NONE else SymbolNames { it in names }
        lastNames = names to next
        return next
    }
}

/** A compact set of names as sorted, distinct 64-bit hashes; membership is a binary search. */
internal class NameHashes private constructor(
    private val hashes: LongArray,
) {
    val size: Int get() = hashes.size

    fun isEmpty(): Boolean = hashes.isEmpty()

    operator fun contains(name: String): Boolean = hashes.binarySearch(hash(name)) >= 0

    override fun equals(other: Any?): Boolean = other is NameHashes && hashes.contentEquals(other.hashes)

    override fun hashCode(): Int = hashes.contentHashCode()

    /** Collects hashes into a growing array; [build] sorts them and drops duplicates. */
    class Builder {
        private var hashes = LongArray(1024)
        private var count = 0

        operator fun plusAssign(name: String) {
            if (count == hashes.size) hashes = hashes.copyOf(count * 2)
            hashes[count++] = hash(name)
        }

        fun build(): NameHashes {
            if (count == 0) return NameHashes(LongArray(0))
            val sorted = hashes.copyOf(count)
            sorted.sort()
            var distinct = 1
            for (i in 1 until sorted.size) if (sorted[i] != sorted[distinct - 1]) sorted[distinct++] = sorted[i]
            return NameHashes(if (distinct == sorted.size) sorted else sorted.copyOf(distinct))
        }
    }

    companion object {
        fun of(names: Iterable<String>): NameHashes = Builder().also { b -> names.forEach { b += it } }.build()

        /** 64-bit FNV-1a over both bytes of each UTF-16 code unit. */
        internal fun hash(name: String): Long {
            var h = -0x340d631b7bdddcdbL
            for (c in name) {
                h = (h xor (c.code.toLong() and 0xFF)) * 0x100000001b3L
                h = (h xor (c.code.toLong() ushr 8)) * 0x100000001b3L
            }
            return h
        }
    }
}

/**
 * The [IdFilter] that [ProjectSymbols.namesNow] restricts indexes with by default. Registered in plugin.xml so that tests get
 * [UnfilteredSymbolIdFilter] through `testServiceImplementation`.
 */
internal interface SymbolIdFilter {
    fun projectFilter(project: Project): IdFilter?
}

/** Limits indexes to the files of [project], leaving out libraries and the JDK. */
internal class ProjectSymbolIdFilter : SymbolIdFilter {
    override fun projectFilter(project: Project): IdFilter? = IdFilter.getProjectIdFilter(project, false)
}

/**
 * No filter, for tests: once anything in the test JVM has built the project filter, files a light fixture adds later are
 * missing from it, so symbol links in those files would not resolve.
 */
internal class UnfilteredSymbolIdFilter : SymbolIdFilter {
    override fun projectFilter(project: Project): IdFilter? = null
}
