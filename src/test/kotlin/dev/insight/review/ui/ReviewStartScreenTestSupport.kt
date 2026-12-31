package dev.insight.review.ui

import com.intellij.openapi.project.Project
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewVocabulary
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

/** Two sources named after [prefix]; the first is applied until the other is. */
internal class FakeStartSources(
    prefix: String,
    override val fields: JComponent = JPanel().apply { add(JLabel("Input")) },
    override val details: JComponent? = null,
) : ReviewStartSources {
    override val options = listOf("one", "two").map { ReviewStartSource("$prefix-$it", "$prefix $it", "Hint of $it") }
    override var applied = options.first()
    override val shown get() = previewed ?: applied
    var selected = applied
    var previewed: ReviewStartSource? = null
    var problem: String? = null
    var applications = 0

    override fun select(source: ReviewStartSource) {
        selected = source
    }

    override fun preview(): String? {
        if (problem == null) previewed = selected
        return problem
    }

    override fun apply(): String? {
        applications++
        if (problem == null) applied = selected
        return problem
    }

    override fun refresh() = Unit

    override fun remember() = Unit
}

internal fun startScreen(
    project: Project,
    vocabulary: ReviewVocabulary,
    pipelines: List<ReviewPipeline> = emptyList(),
    sources: ReviewStartSources = FakeStartSources(if (vocabulary === ReviewVocabulary.DIFF) "diff" else "code"),
    status: JLabel = JLabel(),
    proceed: () -> Unit = {},
) = ReviewStartScreen(
    project,
    vocabulary,
    ReviewStartText("Files", ""),
    sources,
    JPanel(),
    status,
    pipelines,
) { proceed() }
