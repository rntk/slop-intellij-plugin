package dev.insight.linkedtext

import com.intellij.ui.awt.RelativePoint
import javax.swing.JComponent

/**
 * What the Context picker shows for a link or a selection. Opaque here, since the picker is above this package: its own pick
 * type is the only implementation, and only [LinkedTextActions] reads it.
 */
internal interface LinkContextPick

/** Text selected in a view of linked text: the [links] in it, how their paths resolve, and the [label] the picker gives it. */
internal class LinkedTextSelection(
    val selection: ReportTextSelection,
    val links: List<ReportLink>,
    val label: String,
    val absolutePath: (String) -> String?,
)

/**
 * The features above this package that linked text offers: the Context picker, and through it a chat about selected text.
 * A project service rather than a constructor parameter, so every pane has them and none can be built without them.
 */
internal interface LinkedTextActions {
    /**
     * Offers the Context picker for the file or directory [link] names, resolved to [path] and [absolutePath], over [owner]
     * at [at]. [captured] is what the view's navigator captured for the link; without it, or when it finds nothing, the
     * project's own file or directory is offered. Call on the EDT; [captured] runs in a background read action.
     */
    fun showLinkContext(
        link: ReportLink,
        path: String,
        absolutePath: String?,
        owner: JComponent,
        at: RelativePoint,
        captured: (() -> LinkContextPick?)?,
    )

    /**
     * Offers the Context picker for [selection] over [owner] at [at], with a chat about the text and the files it links to.
     * [captured] replaces the pick when the view has more to offer. Call on the EDT; [captured] runs in a background read action.
     */
    fun showSelectionContext(
        selection: LinkedTextSelection,
        owner: JComponent,
        at: RelativePoint,
        captured: (() -> LinkContextPick)? = null,
    )
}
