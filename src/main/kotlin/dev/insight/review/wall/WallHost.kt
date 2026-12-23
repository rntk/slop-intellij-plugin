package dev.insight.review.wall

import dev.insight.review.ui.AtomRowTransitions
import javax.swing.JComponent

/**
 * What the parts of a [WallView] read from it and ask of it. Everything is read live: the zoom, mode and blocks change while the
 * parts stay.
 */
internal interface WallHost {
    val labels: WallLabels
    val chats: WallChats?
    val surface: JComponent
    val mode: WallMode
    val zoom: Double

    /** The blocks in the scope's file order. */
    val views: List<WallView.BlockView>
    val activePath: String?
    val cardMotion: AtomRowTransitions
    val loadChunk: Int
    val totalFilesCount: Int
    val shownFilesCount: Int
    val remainingFilesCount: Int

    /** Measures at 100%. */
    fun metrics(): WallMetrics

    fun activate(view: WallView.BlockView)

    /** Loads the next chunk of files onto the wall. */
    fun loadMore()

    fun chatShown(path: String): Boolean

    fun toggleChat(path: String)
}
