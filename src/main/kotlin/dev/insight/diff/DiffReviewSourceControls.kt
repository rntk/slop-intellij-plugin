package dev.insight.diff

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.ComboBox
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.ui.onDocumentChange
import dev.insight.ui.accessibleAs
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.event.ActionListener
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.text.JTextComponent

/**
 * The repository and revisions of a comparison, showing only the ones its [mode] needs. They make up a [draft], which nothing
 * loads until the Start page previews or applies it; [onEdit] hears of every change to them, and Enter in a revision field calls
 * [onSubmit].
 */
internal class DiffReviewSourceControls(
    private val onEdit: () -> Unit = {},
    private val onSubmit: () -> Unit = {},
) : JPanel(GridBagLayout()) {
    var mode = ReviewDiffMode.LOCAL
        set(value) {
            field = value
            updateFields()
        }
    private val repository = ComboBox<ReviewRepository>().apply { name = "diffRepository" }
    private val base =
        ComboBox(arrayOf("HEAD", "HEAD^")).apply {
            isEditable = true
            name = "diffBase"
        }
    private val target =
        ComboBox(arrayOf("HEAD", "HEAD^")).apply {
            isEditable = true
            name = "diffTarget"
        }
    private val swapButton =
        JButton(AllIcons.Actions.SwapPanels).apply {
            name = "diffSwap"
            toolTipText = "Swap Base and Target"
            accessibleAs("Swap Base and Target")
            isBorderPainted = false
            isContentAreaFilled = false
            isOpaque = false
            isFocusable = true
            val size = JBUI.scale(26)
            preferredSize = Dimension(size, size)
            minimumSize = Dimension(size, size)
            addActionListener { swapRevisions() }
        }
    private val help = JLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private var repositoryError: String? = null
    private var suppressEdit = false
    private val repositoryLabel = JLabel("Repository")
    private val baseLabel = JLabel("Base")
    private val targetLabel = JLabel("Target")

    init {
        listOf(base, target).forEach { combo ->
            // Enter in the open list only picks a revision.
            val submit = ActionListener { if (!combo.isPopupVisible) onSubmit() }
            (combo.editor.editorComponent as? JTextField)?.addActionListener(submit) ?: combo.editor.addActionListener(submit)
            (combo.editor.editorComponent as? JTextComponent)?.document?.addDocumentListener(onDocumentChange(::edited))
            combo.addActionListener { edited() }
        }
        val labels = listOf(repositoryLabel, baseLabel, targetLabel)
        val fields = listOf(repository, base, target)
        // Keep the field column stable when repository/ref rows are hidden.
        val labelWidth = labels.maxOf { it.preferredSize.width }
        val fieldHeight = fields.maxOf { it.preferredSize.height }
        labels.zip(fields).forEachIndexed { index, (label, field) ->
            label.labelFor = field
            // The text of an editable combo box takes the focus itself.
            (field.editor.editorComponent as? JComponent)?.accessibleAs(label.text)
            field.accessibleAs(label.text)
            label.preferredSize = Dimension(labelWidth, label.preferredSize.height)
            label.minimumSize = label.preferredSize
            add(
                label,
                GridBagConstraints().apply {
                    gridx = 0
                    gridy = index
                    anchor = GridBagConstraints.WEST
                    insets = JBUI.insets(0, 0, 4, 8)
                },
            )
            field.preferredSize = Dimension(field.preferredSize.width, fieldHeight)
            field.minimumSize = Dimension(0, fieldHeight)
            add(
                field,
                GridBagConstraints().apply {
                    gridx = 1
                    gridy = index
                    weightx = 1.0
                    fill = GridBagConstraints.HORIZONTAL
                    insets = JBUI.insetsBottom(4)
                },
            )
        }
        add(
            swapButton,
            GridBagConstraints().apply {
                gridx = 2
                gridy = 1
                gridheight = 2
                anchor = GridBagConstraints.CENTER
                insets = JBUI.insets(0, 6, 4, 0)
            },
        )
        help.minimumSize = Dimension(0, help.getFontMetrics(help.font).height)
        add(
            help,
            GridBagConstraints().apply {
                gridx = 1
                gridy = fields.size
                gridwidth = 2
                weightx = 1.0
                fill = GridBagConstraints.HORIZONTAL
            },
        )
        base.toolTipText = "Choose a branch or type a tag, commit hash or revision such as HEAD~3"
        target.toolTipText = base.toolTipText
        repository.addActionListener {
            updateRefs()
            edited()
        }
        isOpaque = false
        updateFields()
    }

    /** Uncommitted changes take none of the inputs. */
    private fun edited() {
        if (!suppressEdit && mode != ReviewDiffMode.LOCAL) onEdit()
    }

    /** Swaps the Base and Target revision expressions and notifies listeners once. */
    fun swapRevisions() {
        if (mode.usesWorkingTree) return
        val oldBase =
            base.editor.item
                ?.toString()
                .orEmpty()
        val oldTarget =
            target.editor.item
                ?.toString()
                .orEmpty()
        suppressEdit = true
        try {
            base.selectedItem = oldTarget
            base.editor.item = oldTarget
            target.selectedItem = oldBase
            target.editor.item = oldBase
        } finally {
            suppressEdit = false
        }
        edited()
    }

    /** The comparison to review; its revisions are as typed, so validate it before loading. */
    fun draft() =
        ReviewDiffRequest(
            mode,
            (repository.selectedItem as? ReviewRepository)?.path,
            base.editor.item
                ?.toString()
                .orEmpty(),
            target.editor.item
                ?.toString()
                .orEmpty(),
        )

    /** Fills in the revisions of an earlier comparison. */
    fun showRevisions(
        baseRevision: String,
        targetRevision: String,
    ) {
        suppressEdit = true
        try {
            base.selectedItem = baseRevision
            target.selectedItem = targetRevision
        } finally {
            suppressEdit = false
        }
    }

    fun setRepositories(
        repositories: List<ReviewRepository>,
        preferredPath: String? = null,
    ) {
        val selected = (repository.selectedItem as? ReviewRepository)?.path
        repositoryError = null
        suppressEdit = true
        try {
            repository.model = DefaultComboBoxModel(repositories.toTypedArray())
            (repositories.firstOrNull { it.path == selected } ?: repositories.firstOrNull { it.path == preferredPath })
                ?.let { repository.selectedItem = it }
            updateRefs()
        } finally {
            suppressEdit = false
        }
        updateFields()
        edited()
    }

    fun setRepositoryError(message: String) {
        repositoryError = "Could not load repositories: $message"
        updateFields()
    }

    private fun updateRefs() {
        val refs = (repository.selectedItem as? ReviewRepository)?.refs ?: listOf("HEAD", "HEAD^")
        val wasSuppressed = suppressEdit
        suppressEdit = true
        try {
            for (combo in listOf(base, target)) {
                val selected = combo.editor.item?.toString() ?: "HEAD"
                combo.model = DefaultComboBoxModel(refs.toTypedArray())
                combo.selectedItem = selected
            }
        } finally {
            suppressEdit = wasSuppressed
        }
    }

    private fun updateFields() {
        val selected = mode
        listOf(repositoryLabel, repository, baseLabel, base).forEach {
            it.isVisible = selected != ReviewDiffMode.LOCAL
        }
        targetLabel.isVisible = !selected.usesWorkingTree
        target.isVisible = !selected.usesWorkingTree
        swapButton.isVisible = !selected.usesWorkingTree
        help.text =
            when {
                selected != ReviewDiffMode.LOCAL && repositoryError != null -> repositoryError
                selected != ReviewDiffMode.LOCAL && repository.itemCount == 0 -> "No Git repositories available"
                selected == ReviewDiffMode.LOCAL -> ""
                selected == ReviewDiffMode.WORKING_TREE -> "Base → current working tree (includes unsaved edits)"
                selected == ReviewDiffMode.REVISIONS -> "Base → target · tip-to-tip comparison"
                else -> "Common ancestor of base and target → target"
            }
        help.toolTipText = help.text
        // Uncommitted changes need no input, so they take no space beneath their row.
        help.isVisible = selected != ReviewDiffMode.LOCAL
        revalidate()
        repaint()
    }
}
