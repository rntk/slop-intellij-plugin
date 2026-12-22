package dev.insight.review.ui

import com.intellij.openapi.project.Project
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewVocabulary
import javax.swing.JPanel

internal fun startScreen(
    project: Project,
    vocabulary: ReviewVocabulary,
    pipelines: List<ReviewPipeline> = emptyList(),
    proceed: () -> Unit = {},
) = ReviewStartScreen(
    project,
    vocabulary,
    ReviewStartText("Review", "", "Source", "", "Files", ""),
    JPanel(),
    JPanel(),
    pipelines,
) { proceed() }
