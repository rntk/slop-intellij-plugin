package dev.insight.review.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.codeFile
import dev.insight.context.ContextKeys
import dev.insight.context.ContextPick
import dev.insight.context.ContextScopeKind
import dev.insight.context.ReviewDestination
import dev.insight.linkedtext.ReportLink
import dev.insight.linkedtext.ReportTargetKind
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import dev.insight.review.ReviewSummaryTree
import dev.insight.review.buildSummaryTree

class ReviewScopeContextTest : BasePlatformTestCase() {
    private val code = listOf(codeFile("src/A.kt", "fun a() = 1\n"), codeFile("src/B.kt", "fun b() = 2\n"))
    private val diffs =
        listOf(ReviewFile("src/C.kt", "/project/src/C.kt", null, "modified", "@@ -1 +1 @@\n-x\n+y\n", "c", "x\n", "y\n"))

    private fun scope(
        files: List<ReviewSource>,
        tree: ReviewSummaryTree? = null,
        diff: Boolean = false,
    ) = ReviewChatScope(
        files = { files },
        summaryTree = { tree },
        destinations = { mapOf(ReviewDestination.ATOMS to {}) },
        summaryActions = null,
        openOnWall = null,
        isDiffReview = diff,
    )

    fun testAReviewWithoutSummariesOffersItsFolderWithTheReviewsViews() {
        val pick = captureReviewScopePick(project, scope(code))()!!

        assertEquals(ContextScopeKind.DIRECTORY, pick.candidates.single().kind)
        assertEquals(listOf("src/A.kt", "src/B.kt"), pick.candidates.single().files)
        assertEquals(setOf(ReviewDestination.ATOMS), pick.data[ContextKeys.REVIEW_DESTINATIONS]?.keys)
    }

    fun testADiffReviewOffersItsChangesAndASummarisedReviewItsRoot() {
        val diffPick = captureReviewScopePick(project, scope(diffs, diff = true))()!!
        assertTrue(diffPick.candidates.any { it.kind == ContextScopeKind.FILE_DIFF })

        val summarised = captureReviewScopePick(project, scope(code, buildSummaryTree(code)))()!!
        assertEquals(listOf("src/A.kt", "src/B.kt"), summarised.candidates.first().files)
    }

    fun testAnEmptyReviewHasNothingToPick() {
        assertNull(captureReviewScopePick(project, scope(emptyList()))())
    }

    fun testChatLinksFavourTheReviewsFiles() {
        val navigator = reviewChatNavigator(project, scope(code))
        val inScope = ReportLink(0, "A.kt", ReportTargetKind.FILE, listOf("src/A.kt"))

        assertEquals(listOf("src/A.kt", "src/B.kt"), navigator.contextFiles())
        assertEquals(listOf("src/A.kt", "src/B.kt"), navigator.extraFiles())
        assertEquals("src/A.kt", navigator.preferredFile(listOf("other/A.kt", "src/A.kt")))
        assertEquals("src/A.kt", navigator.rankFiles(listOf("other/A.kt", "src/A.kt")).first())
        assertEquals(
            dev.insight.linkedtext.linkTooltip(inScope, inReviewScope = true, isDiffReview = false),
            navigator.linkTooltip(inScope),
        )
        val pick = navigator.captureContextPick(inScope, "src/A.kt", "/project/src/A.kt")!!.invoke() as ContextPick
        assertEquals("src/A.kt", pick.candidates.first().path)
    }
}
