package dev.insight.review.ui

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import dev.insight.review.safety.scanner.ScannerOutput
import dev.insight.review.safety.scanner.ScannerWorkspace
import dev.insight.ui.accessibleAs
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

/** Adds or edits one scanner. Nothing is saved here: the caller takes [form] after OK. */
internal class SafetyScannerDialog(
    project: Project?,
    title: String,
    initial: ScannerForm,
    private val otherNames: Collection<String>,
) : DialogWrapper(project, true) {
    internal val nameField = JBTextField(initial.name).apply { named("name", "Name") }
    internal val executableField =
        TextFieldWithBrowseButton().apply {
            text = initial.executable
            textField.named("executable", "Executable")
            addBrowseFolderListener(project, FileChooserDescriptorFactory.createSingleFileDescriptor().withTitle("Choose Program"))
        }
    internal val argumentsField = area(initial.arguments, 7).apply { named("arguments", "Arguments, one per line") }
    internal val outputField =
        ComboBox(ScannerOutput.entries.toTypedArray()).apply {
            named("output", "Output format")
            selectedItem = initial.output
            renderer =
                SimpleListCellRenderer.create("") {
                    if (it == ScannerOutput.SARIF) "SARIF" else "Lines: path:line[:column]: message"
                }
        }
    internal val workspaceField =
        ComboBox(ScannerWorkspace.entries.toTypedArray()).apply {
            named("workspace", "Where it runs")
            selectedItem = initial.workspace
            renderer =
                SimpleListCellRenderer.create("") {
                    if (it == ScannerWorkspace.SNAPSHOT) "Temporary copy of the reviewed files" else "Project directory"
                }
        }
    internal val timeoutField = JBTextField(initial.timeoutSeconds, 8).apply { named("timeout", "Timeout in seconds") }
    internal val exitCodesField = JBTextField(initial.findingExitCodes).apply { named("exit-codes", "Exit codes that mean findings") }
    internal val descriptionField = area(initial.description, 3).apply { named("description", "Description") }
    internal val preview =
        area("", 3).apply {
            named("preview", "Command preview")
            isEditable = false
            lineWrap = true
        }

    val form: ScannerForm
        get() =
            ScannerForm(
                nameField.text,
                executableField.text,
                argumentsField.text,
                outputField.selectedItem as ScannerOutput,
                workspaceField.selectedItem as ScannerWorkspace,
                timeoutField.text,
                exitCodesField.text,
                descriptionField.text,
            )

    init {
        this.title = title
        val listener =
            object : DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) = updatePreview()
            }
        executableField.textField.document.addDocumentListener(listener)
        argumentsField.document.addDocumentListener(listener)
        updatePreview()
        init()
    }

    private fun updatePreview() {
        preview.text = commandPreview(executableField.text.trim(), form.argumentList)
    }

    override fun getPreferredFocusedComponent(): JComponent = nameField

    public override fun doValidate(): ValidationInfo? {
        val problem = form.problem(otherNames) ?: return null
        val component: JComponent =
            when (problem.field) {
                ScannerField.NAME -> nameField
                ScannerField.EXECUTABLE -> executableField.textField
                ScannerField.TIMEOUT -> timeoutField
                ScannerField.EXIT_CODES -> exitCodesField
            }
        return ValidationInfo(problem.message, component)
    }

    override fun createCenterPanel(): JComponent {
        val form =
            FormBuilder
                .createFormBuilder()
                .addComponent(
                    plainText("safety-scanner-permissions").apply {
                        text = "This program runs on your computer with your own permissions. Only add programs you trust."
                    },
                ).addLabeledComponent("&Name:", nameField)
                .addLabeledComponent("E&xecutable:", executableField)
                .addTooltip("A program name found on PATH, or a full path.")
                .addLabeledComponent("&Arguments:", JBScrollPane(argumentsField), true)
                .addTooltip("One per line, passed as typed, without a shell. {dir} is the directory to scan.")
                .addTooltip("{output} is a file for the report; without it the report is read from standard output.")
                .addLabeledComponent("Output &format:", outputField)
                .addLabeledComponent("&Runs in:", workspaceField)
                .addLabeledComponent("&Timeout (seconds):", timeoutField)
                .addLabeledComponent("Exit &codes with findings:", exitCodesField)
                .addTooltip("Besides 0. Any other exit code is a failure.")
                .addLabeledComponent("&Description:", JBScrollPane(descriptionField), true)
                .addTooltip("Say here whether it uses the network.")
                .addLabeledComponent("Command:", JBScrollPane(preview), true)
                .panel
        return JBScrollPane(form).apply {
            border = JBUI.Borders.empty()
            preferredSize = Dimension(JBUI.scale(560), JBUI.scale(520))
        }
    }

    private fun area(
        text: String,
        rows: Int,
    ) = JBTextArea(text, rows, 40).apply { focusByTab() }

    private fun JComponent.named(
        id: String,
        label: String,
    ) {
        name = "safety-scanner-$id"
        accessibleAs(label)
    }
}
