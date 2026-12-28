package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import dev.insight.review.constructs.ConstructIgnore
import dev.insight.review.constructs.ConstructReport
import dev.insight.review.constructs.ConstructSearch
import dev.insight.review.constructs.ConstructSearchField
import dev.insight.review.constructs.ConstructSide
import dev.insight.settings.PreferenceKeys
import java.awt.BorderLayout
import javax.swing.JButton
import javax.swing.JCheckBoxMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JToggleButton
import javax.swing.SwingConstants
import javax.swing.Timer
import javax.swing.event.DocumentEvent

/**
 * The filters every tab and Export share, apart from the rank question: kinds, ignored paths, changed lines, and search,
 * with the controls that edit them. The ignore patterns are remembered per project.
 */
internal class ConstructFilters(
    private val project: Project?,
    /** The source that the search looks in; null when it is not available. */
    private val sourceText: (path: String, side: ConstructSide) -> String?,
    kindsChanged: () -> Unit,
    changedOnlyToggled: () -> Unit,
    /** The ignored paths or the search changed, and with them the occurrences of every kind. */
    private val scopeChanged: () -> Unit,
    /** The ignore editor was opened or closed. */
    private val relayout: () -> Unit,
) : Disposable {
    var ignore: ConstructIgnore = ConstructIgnore.NONE
        private set
    var search: ConstructSearch = ConstructSearch.NONE
        private set
    private var syncingSearchText = false
    private var syncingIgnoreText = false

    /** Multi-select chooser of construct categories and kinds; starts with the error-handling category. */
    val kindChooser = ConstructKindChooser { kindsChanged() }

    val changedOnlyCheckBox =
        JBCheckBox("Changed lines only").apply {
            name = "constructs-changed-only"
            toolTipText = "Show only construct occurrences touching added or modified diff lines"
            isVisible = false
            addActionListener {
                changedOnlyToggled()
            }
        }

    val ignorePatternsArea =
        JBTextArea(3, 40).apply {
            name = "constructs-ignore-patterns"
            font = JBFont.regular()
            emptyText.text = "e.g. test/, *Test.kt, legacy-module/, **/__tests__/**"
            toolTipText = "<html>Gitignore-style patterns (one per line or comma-separated; <code>#</code> for comments):<br>" +
                "<code>test/</code> or <code>legacy-module/</code> ignores a folder or module at any depth;<br>" +
                "<code>*Test.kt</code> or <code>*.spec.ts</code> ignores matching file names;<br>" +
                "<code>src/test/**</code> or <code>**/__tests__/**</code> matches paths.<br>" +
                "Hidden paths are left out of every tab, ranking, and export.</html>"
            document.addDocumentListener(
                object : DocumentAdapter() {
                    override fun textChanged(e: DocumentEvent) {
                        if (!syncingIgnoreText) onIgnoreTextChanged()
                    }
                },
            )
        }

    val clearIgnoreButton =
        JButton("Clear").apply {
            name = "constructs-ignore-clear"
            toolTipText = "Clear all ignore patterns"
            isEnabled = false
            addActionListener { ignorePatternsArea.text = "" }
        }

    val ignoreConstructLabel =
        JBLabel().apply {
            name = "constructs-ignore-error"
            foreground = NamedColorUtil.getErrorForeground()
            isVisible = false
        }

    val ignorePanel: JPanel =
        JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            name = "constructs-ignore-panel"
            isVisible = false
            border =
                JBUI.Borders.compound(
                    JBUI.Borders.customLineTop(JBColor.border()),
                    JBUI.Borders.empty(6, 0, 2, 0),
                )
            add(
                JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    isOpaque = false
                    add(
                        JBLabel("Ignore patterns (gitignore-style, one per line or comma-separated)").apply {
                            foreground = UIUtil.getContextHelpForeground()
                            font = JBFont.small()
                        },
                        BorderLayout.WEST,
                    )
                    add(clearIgnoreButton, BorderLayout.EAST)
                },
                BorderLayout.NORTH,
            )
            add(JBScrollPane(ignorePatternsArea), BorderLayout.CENTER)
            add(ignoreConstructLabel, BorderLayout.SOUTH)
        }

    /** Debounces typing in [searchField] so source searches don't run on every keystroke. */
    private val searchDebounce = Timer(SEARCH_DEBOUNCE_MS) { applySearch() }.apply { isRepeats = false }

    val searchField =
        SearchTextField(false).apply {
            name = "constructs-search"
            textEditor.emptyText.text = "Search occurrences (fuzzy; -word excludes)"
            textEditor.toolTipText = "<html>Every word must match the fields chosen on the right, as a substring, " +
                "as letters of one word in order (<code>ioex</code> for <code>IOException</code>), or with one typo.<br>" +
                "A word starting with <code>-</code> hides occurrences containing it.<br>" +
                "Hidden occurrences are left out of every tab, ranking, and export.</html>"
            addDocumentListener(
                object : DocumentAdapter() {
                    override fun textChanged(e: DocumentEvent) {
                        if (!syncingSearchText) searchDebounce.restart()
                    }
                },
            )
        }

    val searchFieldsButton =
        JButton(searchFieldsText(ConstructSearchField.DEFAULT), AllIcons.General.ArrowDown).apply {
            name = "constructs-search-fields"
            toolTipText = "Choose where the search looks: construct, code line, source, or path"
            horizontalTextPosition = SwingConstants.LEADING
            addActionListener { searchFieldsMenu().show(this, 0, height) }
        }

    fun searchFieldsMenu(): JPopupMenu =
        JPopupMenu().apply {
            for (field in ConstructSearchField.entries) {
                add(
                    JCheckBoxMenuItem(field.label, field in search.fields).apply {
                        toolTipText = field.description
                        addActionListener {
                            val fields = if (isSelected) search.fields + field else search.fields - field
                            setSearch(searchField.text, fields)
                        }
                    },
                )
            }
        }

    val searchRow: JPanel =
        JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            name = "constructs-search-row"
            isOpaque = false
            add(searchField, BorderLayout.CENTER)
            add(searchFieldsButton, BorderLayout.EAST)
        }

    val ignoreToggleButton =
        JToggleButton(pathsButtonText(0), AllIcons.General.Filter).apply {
            name = "constructs-ignore-toggle"
            toolTipText = "Hide tests, files, folders, or modules with gitignore-style patterns. " +
                "Hidden paths are left out of every tab, ranking, and export."
            addActionListener {
                ignorePanel.isVisible = isSelected
                relayout()
                if (isSelected) ignorePatternsArea.requestFocusInWindow()
            }
        }

    init {
        val saved =
            project
                ?.let {
                    PropertiesComponent
                        .getInstance(
                            it,
                        ).getValue(PreferenceKeys.CONSTRUCT_IGNORE_PATTERNS, "")
                }.orEmpty()
        if (saved.isNotBlank()) {
            syncingIgnoreText = true
            try {
                ignorePatternsArea.text = saved
            } finally {
                syncingIgnoreText = false
            }
            ignore = runCatching { ConstructIgnore.parse(saved) }.getOrDefault(ConstructIgnore.NONE)
            clearIgnoreButton.isEnabled = true
            ignoreToggleButton.text = pathsButtonText(ignore.size)
        }
    }

    fun setIgnorePatterns(text: String) {
        syncingIgnoreText = true
        try {
            ignorePatternsArea.text = text
        } finally {
            syncingIgnoreText = false
        }
        onIgnoreTextChanged()
    }

    private fun onIgnoreTextChanged() {
        val raw = ignorePatternsArea.text
        clearIgnoreButton.isEnabled = raw.isNotEmpty()
        val parsed =
            try {
                ConstructIgnore.parse(raw)
            } catch (e: IllegalArgumentException) {
                ignoreConstructLabel.text = e.message ?: "Invalid ignore pattern"
                ignoreConstructLabel.isVisible = true
                return
            }
        ignoreConstructLabel.isVisible = false
        ignoreConstructLabel.text = ""
        project?.let {
            PropertiesComponent.getInstance(it).setValue(PreferenceKeys.CONSTRUCT_IGNORE_PATTERNS, raw, "")
        }
        if (parsed == ignore) return
        ignore = parsed
        ignoreToggleButton.text = pathsButtonText(parsed.size)
        scopeChanged()
    }

    /** Sets the search box to [query] over [fields] and applies it at once, skipping the typing debounce. */
    fun setSearch(
        query: String,
        fields: Set<ConstructSearchField> = search.fields,
    ) {
        if (searchField.text != query) {
            syncingSearchText = true
            try {
                searchField.text = query
            } finally {
                syncingSearchText = false
            }
        }
        applySearch(fields)
    }

    private fun applySearch(fields: Set<ConstructSearchField> = search.fields) {
        searchDebounce.stop()
        val next = ConstructSearch(searchField.text, fields)
        searchFieldsButton.text = searchFieldsText(fields)
        if (next == search) return
        val visibleBefore = search.takeUnless { it.isEmpty }
        search = next
        // Changing only the fields of an empty search hides nothing, so there is nothing to rebuild.
        if (visibleBefore == null && next.isEmpty) return
        scopeChanged()
    }

    /** Offers the changed-lines filter for a diff only, unchecking it otherwise. */
    fun showDiffControls(isDiff: Boolean) {
        changedOnlyCheckBox.isVisible = isDiff
        if (!isDiff) changedOnlyCheckBox.isSelected = false
    }

    fun changedOnly(isDiff: Boolean): Boolean = isDiff && changedOnlyCheckBox.isSelected

    /** [report] narrowed by the ignore list, search, kind, and changed-lines filters. */
    fun apply(
        report: ConstructReport,
        isDiff: Boolean,
    ): ConstructReport = report.filtered(kindChooser.selection, changedOnly(isDiff), ignore, search, sourceText)

    /** [report] narrowed by the ignore list and the search, before the kind and changed-lines filters. */
    fun unkinded(report: ConstructReport): ConstructReport = report.filtered(ignore = ignore, search = search, sourceText = sourceText)

    fun appendIgnorePattern(pattern: String) {
        val current = ignorePatternsArea.text.trimEnd()
        ignorePatternsArea.text = if (current.isEmpty()) pattern else "$current\n$pattern"
        if (!ignoreToggleButton.isSelected) {
            ignoreToggleButton.isSelected = true
            ignorePanel.isVisible = true
            relayout()
        }
    }

    override fun dispose() {
        searchDebounce.stop()
        kindChooser.dispose()
    }

    private companion object {
        const val SEARCH_DEBOUNCE_MS = 200

        /** Label of the search-fields button, e.g. `In: Construct, Code line, Path`. */
        fun searchFieldsText(fields: Set<ConstructSearchField>): String =
            if (fields.isEmpty()) "In: nothing" else "In: " + fields.sortedBy { it.ordinal }.joinToString(", ") { it.label }
    }
}
