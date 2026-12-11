package dev.insight.review.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.CodeFile
import dev.insight.context.ContextPick
import dev.insight.context.actions.GitTarget
import dev.insight.context.actions.canTargetGit
import dev.insight.context.actions.gitTargets
import dev.insight.diff.ReviewFile
import dev.insight.review.ReviewSource
import dev.insight.review.TreeRailCard

/** Multi-file Topic and Group picks from the Tree board and Atoms carry their review files through to Git eligibility and targets. */
class ReviewPickGitTargetsTest : BasePlatformTestCase() {
    private val builders: List<Pair<String, (List<ReviewSource>) -> ContextPick?>> =
        listOf(
            "Tree board" to { sources ->
                val card =
                    TreeRailCard("0:core", "Core", "Core > Auth", "Core", 0, sources.map { it.path }.toCollection(LinkedHashSet()), null)
                treeRailCardContextPick(project, card, sources)
            },
            "Atoms" to { sources -> atomTopicContextPick(project, "Core > Auth", sources, AtomsContextHost()) },
        )

    private fun diff(
        path: String,
        workingTree: Boolean = true,
        previousPath: String? = null,
    ) = ReviewFile(
        path,
        "/repo/$path",
        previousPath,
        if (previousPath == null) "modified" else "renamed",
        "@@ -1 +1 @@\n-a\n+b\n",
        path,
        "a\n",
        "b\n",
        workingTree = workingTree,
    )

    private fun check(
        sources: List<ReviewSource>,
        eligible: Boolean,
        targets: List<GitTarget>,
    ) {
        for ((name, build) in builders) {
            val pick = checkNotNull(build(sources)) { name }
            val scope = pick.candidates.single()
            assertEquals(name, eligible, canTargetGit(scope, pick.data))
            assertEquals(name, targets, gitTargets(scope, pick.data))
        }
    }

    fun testHistoricalComparisonIsNotOfferedToGit() {
        check(listOf(diff("src/a.kt", workingTree = false), diff("src/b.kt", workingTree = false)), eligible = false, targets = emptyList())
    }

    fun testWorkingTreeRenameStagesBothNames() {
        check(
            listOf(diff("src/New.kt", previousPath = "src/Old.kt"), diff("src/b.kt")),
            eligible = true,
            targets =
                listOf(
                    GitTarget("src/New.kt", "/repo/src/New.kt", "/repo/src/Old.kt"),
                    GitTarget("src/b.kt", "/repo/src/b.kt"),
                ),
        )
    }

    fun testLinkedProjectFilesTargetTheirPaths() {
        check(
            listOf(CodeFile("src/a.kt", "/repo/src/a.kt", "a\n"), CodeFile("src/b.kt", "/repo/src/b.kt", "b\n")),
            eligible = true,
            targets = listOf(GitTarget("src/a.kt", "/repo/src/a.kt"), GitTarget("src/b.kt", "/repo/src/b.kt")),
        )
    }
}
