package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.CanvasTabKey
import dev.insight.review.ReviewCanvasFile
import dev.insight.review.ReviewCanvasOwner
import dev.insight.review.ReviewVocabulary
import dev.insight.review.openReviewCanvas
import java.awt.BorderLayout
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ScrollPaneConstants

/**
 * A second-level category page in the editor area (e.g. Summaries or Words) showing tiles for its [category]'s subviews.
 * Clicking any tile opens that subview in its own editor tab.
 */
internal class ReviewCategoryScreen(
    private val project: Project,
    vocabulary: ReviewVocabulary,
    val category: ReviewViewOption,
    onOpenView: (CanvasTabKey) -> Unit,
    private val onSelected: () -> Unit = {},
    private val onBackToHub: () -> Unit = {},
) : Disposable {
    private val options = requireNotNull(category.subViews) { "${category.key} is not a category" }
    private var disposed = false

    val tileGrid: ReviewTileGrid by lazy {
        ReviewTileGrid(
            options.map { option ->
                ReviewTile(viewTileId(option.key), option.label, option.tooltip) {
                    tileGrid.setSelected(viewTileId(option.key))
                    onOpenView(option.key)
                }
            },
            accessibleName = "${category.label} views",
        )
    }

    internal val page: JComponent =
        JPanel(BorderLayout()).apply {
            isFocusable = false
            accessibleContext.accessibleName = category.label
            border = JBUI.Borders.empty(20, 28)
            add(
                JPanel(VerticalLayout(JBUI.scale(10))).apply {
                    border = JBUI.Borders.emptyBottom(12)
                    add(JLabel(category.label).apply { font = JBFont.label().asBold().biggerOn(4f) })
                    add(
                        JBTextArea(category.tooltip).apply {
                            isEditable = false
                            isFocusable = false
                            lineWrap = true
                            wrapStyleWord = true
                            isOpaque = false
                            border = null
                            font = JBFont.label()
                            foreground = UIUtil.getContextHelpForeground()
                        },
                    )
                },
                BorderLayout.NORTH,
            )
            add(
                JBScrollPane(
                    tileGrid,
                    ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                    ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
                ).apply {
                    border = JBUI.Borders.empty()
                    isOpaque = false
                    viewport.isOpaque = false
                },
                BorderLayout.CENTER,
            )
            val backActionKey = "review-category-back-to-hub"
            getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).apply {
                put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), backActionKey)
                put(KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, InputEvent.ALT_DOWN_MASK), backActionKey)
            }
            actionMap.put(
                backActionKey,
                object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent?) = onBackToHub()
                },
            )
        }

    val file =
        ReviewCanvasFile(
            object : ReviewCanvasOwner {
                override val canvas: JComponent get() = page
                override val isDisposed: Boolean get() = disposed
                override val canvasTitle: String = vocabulary.canvasTitle
                override val preferredFocusedComponent: JComponent? get() = tileGrid.preferredFocusTarget()

                override fun canvasSelected() {
                    if (!disposed) onSelected()
                }
            },
        ).apply { renameReview(category.label) }

    fun open(focus: Boolean = true) {
        if (!disposed) openReviewCanvas(project, file, focus)
    }

    fun updateEnabled(
        enabled: Boolean,
        reason: String?,
    ) {
        options.forEach {
            tileGrid.setTileEnabled(viewTileId(it.key), enabled, reason)
        }
    }

    fun refreshStats() {
        options.forEach {
            tileGrid.setStats(viewTileId(it.key), it.stats())
        }
    }

    fun setSelected(key: CanvasTabKey) {
        if (options.any { it.key == key }) tileGrid.setSelected(viewTileId(key))
    }

    override fun dispose() {
        disposed = true
        if (!project.isDisposed) FileEditorManager.getInstance(project).closeFile(file)
        file.setValid(false)
    }
}

/**
 * Owns lazy [ReviewCategoryScreen] instances for a review workspace, synchronizing enabled state,
 * tile stats, subview selection, and disposal across the categories among the review's views (those with subviews).
 */
internal class ReviewCategoryRegistry(
    private val project: Project,
    private val vocabulary: ReviewVocabulary,
    private val parentDisposable: Disposable,
    private val isDisposed: () -> Boolean,
    private val enabledState: () -> Pair<Boolean, String?>,
    private val selectedCanvasKey: () -> CanvasTabKey?,
    private val onOpenView: (CanvasTabKey) -> Unit,
    private val onSelectCategory: (CanvasTabKey) -> Unit,
    private val onBackToHub: () -> Unit = {},
    viewsProvider: () -> List<ReviewViewOption>,
) {
    private val categories: List<ReviewViewOption> by lazy { viewsProvider().filter { it.subViews != null } }
    private val byKey: Map<CanvasTabKey, ReviewViewOption> by lazy { categories.associateBy { it.key } }
    private val parentBySubView: Map<CanvasTabKey, CanvasTabKey> by lazy {
        buildMap {
            for (category in categories) {
                for (subView in category.subViews.orEmpty()) {
                    put(subView.key, category.key)
                }
            }
        }
    }
    private val screens = linkedMapOf<CanvasTabKey, ReviewCategoryScreen>()

    /** Returns the [ReviewCategoryScreen] for [key], creating and registering it on first access. */
    fun screen(key: CanvasTabKey): ReviewCategoryScreen =
        screens.getOrPut(key) {
            val category = requireNotNull(byKey[key]) { "Unknown review view category: $key" }
            ReviewCategoryScreen(
                project = project,
                vocabulary = vocabulary,
                category = category,
                onOpenView = onOpenView,
                onSelected = { onSelectCategory(category.key) },
                onBackToHub = onBackToHub,
            ).also { created ->
                if (!isDisposed()) Disposer.register(parentDisposable, created)
                val (enabled, reason) = enabledState()
                created.updateEnabled(enabled, reason)
                created.refreshStats()
                selectedCanvasKey()?.let { created.setSelected(it) }
            }
        }

    /** Opens the category screen for [key] if [key] is a registered category; returns false otherwise. */
    fun open(
        key: CanvasTabKey,
        focus: Boolean = true,
    ): Boolean {
        if (key !in byKey) return false
        if (!isDisposed()) screen(key).open(focus)
        return true
    }

    /**
     * If [subViewKey] belongs to a registered category, selects its tile on that category's screen (if created)
     * and returns the parent category's [CanvasTabKey]; otherwise returns null.
     */
    fun selectSubView(subViewKey: CanvasTabKey): CanvasTabKey? {
        val parent = parentBySubView[subViewKey] ?: return null
        screens[parent]?.setSelected(subViewKey)
        return parent
    }

    fun updateEnabled(
        enabled: Boolean,
        reason: String?,
    ) {
        screens.values.forEach { it.updateEnabled(enabled, reason) }
    }

    fun refreshStats() {
        screens.values.forEach { it.refreshStats() }
    }
}
