package dev.insight.review.ui

import dev.insight.InsightBundle
import dev.insight.review.atoms.AtomChatFocus

/** Text shown by the Atoms chat button and dock, kept independent of Swing. */
internal fun atomChatTooltip(
    what: String,
    marker: AtomChatMarker,
): String =
    when {
        marker.open -> InsightBundle.message("atoms.chat.tooltip.open", what)
        marker.busy -> InsightBundle.message("atoms.chat.tooltip.busy", what)
        marker.talked && marker.questions > 0 ->
            InsightBundle.message(
                if (marker.questions == 1) "atoms.chat.tooltip.continue.one" else "atoms.chat.tooltip.continue.many",
                what,
                marker.questions.toString(),
            )
        marker.talked -> InsightBundle.message("atoms.chat.tooltip.continue", what)
        else -> InsightBundle.message("atoms.chat.tooltip.ask", what)
    }

internal fun atomChatPlaceholder(focus: AtomChatFocus): String =
    when (focus) {
        is AtomChatFocus.Sentence -> InsightBundle.message("atoms.chat.placeholder.sentence")
        is AtomChatFocus.Block -> InsightBundle.message("atoms.chat.placeholder.level", focus.levelLabel.lowercase())
        is AtomChatFocus.File -> InsightBundle.message("atoms.chat.placeholder.file", focus.title)
        is AtomChatFocus.Topic -> InsightBundle.message("atoms.chat.placeholder.level", focus.levelLabel.lowercase())
        is AtomChatFocus.Review -> InsightBundle.message("atoms.chat.placeholder.review")
    }

internal fun atomChatWhere(focus: AtomChatFocus): String? =
    when (focus) {
        is AtomChatFocus.Sentence -> focus.unit.path
        is AtomChatFocus.Block -> focus.unit.path
        is AtomChatFocus.File -> focus.path.substringBeforeLast('/', "").ifEmpty { null }
        is AtomChatFocus.Topic -> fileCountText(focus.files.size)
        is AtomChatFocus.Review -> fileCountText(focus.files.size)
    }

private fun fileCountText(count: Int) =
    InsightBundle.message(if (count == 1) "atoms.file.count.one" else "atoms.file.count.many", count.toString())

/** The notice a new chat about [focus] opens with. */
internal fun atomChatWelcome(focus: AtomChatFocus?): String =
    when (focus) {
        is AtomChatFocus.Sentence -> InsightBundle.message("atoms.chat.welcome.sentence")
        is AtomChatFocus.Block -> InsightBundle.message("atoms.chat.welcome.block", focus.title)
        is AtomChatFocus.File -> InsightBundle.message("atoms.chat.welcome.file", focus.title)
        is AtomChatFocus.Topic -> InsightBundle.message("atoms.chat.welcome.topic", focus.noun.lowercase(), focus.title)
        is AtomChatFocus.Review, null -> InsightBundle.message("atoms.chat.welcome.review")
    }
