package dev.insight.architecture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/** Keeps package dependencies pointing downwards. Known exceptions are in [BASELINE], which may only shrink. */
class PackageLayeringTest {
    private val sources: List<SourceFile> by lazy {
        val root = File(SOURCE_ROOT)
        assertTrue("No sources at ${root.absolutePath}; run from the project directory", root.isDirectory)
        root
            .walk()
            .filter { it.extension == "kt" }
            .map { SourceFile(it.relativeTo(root).invariantSeparatorsPath, it.readText()) }
            .sortedBy { it.path }
            .toList()
    }

    private val references: List<Reference> by lazy { sources.flatMap(::references) }

    /** The other checks take a file's package from its directory. */
    @Test
    fun packageDeclarationsMatchDirectories() {
        val misplaced = misplacedFiles(sources)
        if (misplaced.isNotEmpty()) {
            fail(misplaced.joinToString("\n", prefix = "Move these files or fix their package declarations:\n"))
        }
    }

    @Test
    fun everyPackageHasALayer() {
        val packages =
            sources.map { it.packageName.substringBefore('.') }.filter { it.isNotEmpty() } +
                references.mapNotNull { it.targetTop }
        val unlisted = unlistedPackages(packages, LAYERS)
        assertTrue(
            "Add these packages to LAYERS in PackageLayeringTest, above everything they import: $unlisted",
            unlisted.isEmpty(),
        )
    }

    @Test
    fun importsFollowTheLayers() {
        val resource = checkNotNull(javaClass.getResource(BASELINE)) { "Missing test resource $BASELINE" }
        val baseline = resource.readText().lines().filter { it.isNotBlank() }
        assertEquals("Keep $BASELINE sorted and free of duplicates", baseline.distinct().sorted(), baseline)

        val diff = compareWithBaseline(violations(references, LAYERS, FORBIDDEN), baseline)
        val problems =
            listOfNotNull(
                diff.added.section(
                    "New layering violations. Remove these imports (see LAYERS and FORBIDDEN in PackageLayeringTest):",
                ),
                diff.stale.section("Fixed violations. Delete these lines from src/test/resources$BASELINE:"),
            )
        if (problems.isNotEmpty()) fail(problems.joinToString("\n\n", prefix = "\n"))
    }

    @Test
    fun largestPackageCycleOnlyShrinks() {
        val largest = stronglyConnectedComponents(packageGraph(references)).maxBy { it.size }
        assertEquals(
            "The largest package cycle is now ${largest.size}: ${largest.sorted()}. If it grew, remove the new " +
                "dependency; if it shrank, lower LARGEST_CYCLE in PackageLayeringTest.",
            LARGEST_CYCLE,
            largest.size,
        )
    }

    @Test
    fun findsImportsAndQualifiedNamesOutsideCommentsAndStrings() {
        val file =
            SourceFile(
                "review/constructs/A.kt",
                """
                package dev.insight.review.constructs

                import dev.insight.InsightBundle
                import dev.insight.diff.ReviewFile as File
                /* dev.insight.canvas.InComment /* nested */ dev.insight.canvas.StillInComment */
                // dev.insight.canvas.InLineComment
                val id = "dev.insight.canvas.InString ${'$'}{dev.insight.chat.InTemplate.name}"
                val c = '"'
                val tokens = dev.insight.llm.FinishReason.TRUNCATED
                val found =
                    dev.insight.review.ui
                        .find()
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "dev.insight.InsightBundle",
                "dev.insight.diff.ReviewFile",
                "dev.insight.chat.InTemplate",
                "dev.insight.llm.FinishReason",
                "dev.insight.review.ui.find",
            ),
            references(file).map { it.target },
        )
        assertEquals(listOf(null, "diff", "chat", "llm", "review"), references(file).map { it.targetTop })
    }

    @Test
    fun reportsPackageDeclarationsThatDifferFromTheDirectory() {
        val files =
            listOf(
                SourceFile("Root.kt", "package dev.insight\n"),
                SourceFile("review/ui/Match.kt", "/*\npackage dev.insight.core\n*/\npackage dev.insight.review.ui\n"),
                SourceFile("codereview/Moved.kt", "package dev.insight.core\n\nimport dev.insight.diff.ReviewFile\n"),
                SourceFile("core/Missing.kt", "class Missing\n"),
            )
        assertEquals(
            listOf("codereview/Moved.kt declares dev.insight.core", "core/Missing.kt declares no package"),
            misplacedFiles(files),
        )
    }

    @Test
    fun reportsUpwardSidewaysAndForbiddenImports() {
        val references =
            listOf(
                reference("core", "dev.insight.review.Upward"),
                reference("chat", "dev.insight.agent.Sideways"),
                reference("review", "dev.insight.core.Downward"),
                reference("review.constructs", "dev.insight.review.ui.Forbidden"),
                reference("review.wall", "dev.insight.review.ui.Exempt"),
            )
        val layers = listOf(setOf("core"), setOf("agent", "chat"), setOf("review"))
        assertEquals(
            listOf("dev.insight.review.Upward", "dev.insight.agent.Sideways", "dev.insight.review.ui.Forbidden"),
            violations(references, layers, FORBIDDEN).map { it.target },
        )
        assertEquals(listOf("new"), unlistedPackages(listOf("core", "new"), layers))
    }

    @Test
    fun reportsNewViolationsAndStaleBaselineLines() {
        val found = reference("core", "dev.insight.review.New")
        assertEquals(
            BaselineDiff(added = listOf(found.baselineLine), stale = listOf("core/Gone.kt -> dev.insight.review.Gone")),
            compareWithBaseline(listOf(found), listOf("core/Gone.kt -> dev.insight.review.Gone")),
        )
    }

    @Test
    fun findsCycles() {
        val graph = mapOf("a" to setOf("b"), "b" to setOf("c"), "c" to setOf("a", "d"), "d" to emptySet())
        assertEquals(setOf(setOf("a", "b", "c"), setOf("d")), stronglyConnectedComponents(graph).toSet())
    }

    private fun reference(
        packageName: String,
        target: String,
    ) = Reference("${packageName.replace('.', '/')}/A.kt", packageName, target)

    private fun List<String>.section(title: String): String? = takeIf { it.isNotEmpty() }?.joinToString("\n", prefix = "$title\n")

    private companion object {
        const val SOURCE_ROOT = "src/main/kotlin/dev/insight"
        const val BASELINE = "/dev/insight/architecture/layering-baseline.txt"

        /** Size of today's largest cycle between top-level packages. */
        const val LARGEST_CYCLE = 7

        /** Lowest first. A package may import only from layers listed before its own. */
        val LAYERS =
            listOf(
                setOf("core", "prompts"),
                setOf("graph", "llm", "ui"),
                setOf("links", "storage"),
                setOf("agent", "apilog", "decisions"),
                // Builds the LLM and decision clients, so it is above them.
                setOf("settings"),
                // Pure models of the reviewed sources, shared by the context picker and the features above it.
                setOf("model"),
                // Text whose paths and symbols link. The context picker and chat reach it through LinkedTextActions.
                setOf("linkedtext"),
                // Features from here on. The context picker is used by nearly all of the others.
                setOf("context", "enrichment"),
                setOf("callgraph", "chat"),
                setOf("review"),
                setOf("canvas"),
                setOf("diff"),
                setOf("codereview"),
            )

        val FORBIDDEN =
            listOf(
                ForbiddenImport("review", "review.ui", exempt = listOf("review.ui", "review.wall")),
                ForbiddenImport("review", "review.wall", exempt = listOf("review.ui", "review.wall")),
            )
    }
}
