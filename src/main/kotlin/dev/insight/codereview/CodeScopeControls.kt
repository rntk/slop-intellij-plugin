package dev.insight.codereview

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import dev.insight.core.readSynchronously
import dev.insight.model.CodeExclusions
import dev.insight.model.CodeScope
import dev.insight.review.ui.onDocumentChange
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import javax.swing.JLabel
import javax.swing.JPanel

private val LOG = logger<CodeScopeControls>()

/**
 * The scope of a code review: the [wholeProject], or else a folder typed or chosen or an entry file whose dependencies make up
 * the scope, and the patterns of files and folders to exclude from it. They make up a [draft], which nothing reads until the
 * Start page previews or applies it; [onEdit] hears of every change to them, and Enter in a field calls [onSubmit].
 */
internal class CodeScopeControls(
    private val project: Project,
    private val onEdit: () -> Unit = {},
    private val onSubmit: () -> Unit,
) : JPanel(GridBagLayout()) {
    internal val field = TextFieldWithBrowseButton()
    internal val excludeField = JBTextField()
    private val pathLabel = JLabel("Path")

    /** The applied scope; null until one is valid. */
    var current: CodeScope? = null
        private set

    /** Reviews the project root, so no path is asked for. */
    var wholeProject = true
        set(value) {
            field = value
            pathLabel.isVisible = !value
            this.field.isVisible = !value
            revalidate()
            repaint()
        }

    init {
        val descriptor =
            FileChooserDescriptorFactory
                .createSingleFileOrFolderDescriptor()
                .withTitle("Code Review Scope")
                .withDescription("Choose a project folder to review, or an entry file to review with the files it depends on")
        project.guessProjectDir()?.let { descriptor.withRoots(it) }
        field.addBrowseFolderListener(project, descriptor)
        field.toolTipText =
            "Project-relative or absolute folder to review, or an entry file to review with the project files it depends on " +
            "(imports, calls and references, transitively)"
        (field.textField as? JBTextField)?.emptyText?.text = "Folder, or an entry file with its dependencies"
        excludeField.emptyText.text = "Nothing excluded, e.g. *.js, test/, src/legacy, web/**/*.min.css"
        excludeField.toolTipText = "<html>Files and folders to leave out, separated by commas:<br>" +
            "a name such as <code>*.js</code>, <code>test</code> or <code>generated/</code> matches at any depth;<br>" +
            "a path such as <code>src/legacy</code> or <code>web/**/*.js</code> matches from the project root or the folder;<br>" +
            "a trailing <code>/</code> matches folders only, <code>**</code> spans folders. An excluded folder excludes everything in it.</html>"
        listOf(field.textField, excludeField).forEach { text ->
            text.addActionListener { onSubmit() }
            text.document.addDocumentListener(onDocumentChange(onEdit))
        }
        // Labels in one column so both fields start at the same x.
        listOf(pathLabel to field, JLabel("Exclude") to excludeField).forEachIndexed { index, (label, input) ->
            label.labelFor = if (input === field) field.textField else input
            add(
                label,
                GridBagConstraints().apply {
                    gridx = 0
                    gridy = index
                    anchor = GridBagConstraints.WEST
                    insets = JBUI.insets(0, 0, 4, 8)
                },
            )
            add(
                input,
                GridBagConstraints().apply {
                    gridx = 1
                    gridy = index
                    weightx = 1.0
                    fill = GridBagConstraints.HORIZONTAL
                    insets = JBUI.insetsBottom(4)
                },
            )
        }
        isOpaque = false
        wholeProject = true
    }

    /** Shows the applied scope; the project root leaves the last path in place for the next folder review. */
    fun show(scope: CodeScope) {
        current = scope
        if (!scope.isWholeProject && !pathIs(scope)) field.text = scope.path
        if (draftExcludes() != scope.excludes) excludeField.text = CodeExclusions.format(scope.excludes)
    }

    /**
     * The scope the fields ask for; its folder or file must be project content and not excluded. While the path still shows a
     * fixed list of files (adopted from a scoped view), the list stays and only the exclusions apply; editing the path switches
     * to that folder or entry file. Throws [IllegalArgumentException] with a message for the user when a field is invalid.
     */
    fun draft(): CodeScope {
        val excludes = CodeExclusions.parse(excludeField.text)
        val fixed = current?.takeIf { !wholeProject && it.filePaths != null && pathIs(it) }
        if (fixed != null) return fixed.copy(excludes = excludes)
        require(wholeProject || field.text.isNotBlank()) { "Choose a project folder or file." }
        return readSynchronously { codeScope(project, if (wholeProject) "" else field.text) }.copy(excludes = excludes)
    }

    private fun pathIs(scope: CodeScope): Boolean {
        val text =
            field.text
                .trim()
                .replace('\\', '/')
                .trimEnd('/')
                .removePrefix("./")
                .let { if (it == ".") "" else it }
        return text == scope.path || text == scope.absolutePath.trimEnd('/')
    }

    /** The draft patterns; null while they are invalid. */
    private fun draftExcludes(): List<String>? =
        runCatching { CodeExclusions.parse(excludeField.text) }
            .onFailure { LOG.debug("Exclude draft is invalid", it) }
            .getOrNull()
}

/** Whether this is the project root with all its files, rather than a list of them. */
internal val CodeScope.isWholeProject: Boolean get() = path.isEmpty() && !entry && filePaths == null
