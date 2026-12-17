package dev.insight.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.ScrollingUtil
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.DefaultListModel
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent

/**
 * Shows a fuzzy search over [cards] below [owner]. Clicking a result or pressing Enter selects it via [choose].
 */
internal fun <K> showCardSearch(
    owner: JComponent,
    cards: List<CardCandidate<K>>,
    choose: (K) -> Unit,
): JBPopup =
    showSearchPopup(
        owner,
        SearchPopupText(
            title = "Find Card",
            placeholder = "Find a card by name, file or text",
            resultsLabel = "Matching cards",
            noResults = if (cards.isEmpty()) "No cards on the canvas yet" else "No matching cards",
            tooltip = "Fuzzy search: camel humps (\"CSP\"), word starts and parts of names · ↑↓ select · Enter shows the card",
        ),
        find = { query -> searchCards(cards, query).map { SearchPopupItem(it.key, it.name, it.detail) } },
        choose = choose,
    )

internal data class SearchPopupItem<K>(
    val key: K,
    val name: String,
    val detail: String = "",
)

internal data class SearchPopupText(
    val title: String,
    val placeholder: String,
    val resultsLabel: String,
    val noResults: String,
    val tooltip: String,
    val searching: String = "",
)

/** Runs one query at a time and cancels it when the popup closes. */
internal fun <K> showSearchPopup(
    owner: JComponent,
    labels: SearchPopupText,
    listHeight: Int = 320,
    find: suspend (String) -> List<SearchPopupItem<K>>,
    choose: (K) -> Unit,
): JBPopup {
    val search =
        SearchTextField(false).apply {
            textEditor.emptyText.text = labels.placeholder
            textEditor.accessibleAs(labels.title)
            toolTipText = labels.tooltip
        }
    val listModel = DefaultListModel<SearchPopupItem<K>>()
    val list =
        JBList(listModel).apply {
            accessibleAs(labels.resultsLabel)
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer =
                object : ColoredListCellRenderer<SearchPopupItem<K>>() {
                    override fun customizeCellRenderer(
                        list: JList<out SearchPopupItem<K>>,
                        item: SearchPopupItem<K>,
                        index: Int,
                        selected: Boolean,
                        focused: Boolean,
                    ) {
                        append(item.name)
                        if (item.detail.isNotEmpty()) append("  ${item.detail}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                }
        }

    val scope = CoroutineScope(Dispatchers.EDT)
    var searchJob: Job? = null

    fun filter() {
        searchJob?.cancel()
        listModel.clear()
        list.emptyText.text = labels.searching
        val query = search.text
        searchJob =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val items = find(query)
                list.emptyText.text = labels.noResults
                listModel.addAll(items)
                if (items.isNotEmpty()) {
                    list.selectedIndex = 0
                    list.ensureIndexIsVisible(0)
                }
            }
    }
    val panel =
        JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            border = JBUI.Borders.empty(6)
            add(search, BorderLayout.NORTH)
            add(JBScrollPane(list).apply { preferredSize = Dimension(JBUI.scale(520), JBUI.scale(listHeight)) }, BorderLayout.CENTER)
        }
    val popup =
        JBPopupFactory
            .getInstance()
            .createComponentPopupBuilder(panel, search.textEditor)
            .setTitle(labels.title)
            .setRequestFocus(true)
            .setFocusable(true)
            .setMovable(true)
            .setResizable(true)
            .setCancelOnClickOutside(true)
            .createPopup()
    Disposer.register(popup) { scope.cancel() }
    filter()

    fun chooseSelected() {
        val item = list.selectedValue ?: return
        popup.closeOk(null)
        choose(item.key)
    }
    search.addDocumentListener(
        object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = filter()
        },
    )
    search.textEditor.addActionListener { chooseSelected() }
    ScrollingUtil.installActions(list, search.textEditor)
    for (key in listOf(KeyEvent.VK_ENTER, KeyEvent.VK_SPACE)) {
        val actionId = "insight.cardSearch.choose.$key"
        list.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), actionId)
        list.actionMap.put(
            actionId,
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) = chooseSelected()
            },
        )
    }
    list.addMouseListener(
        object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(e) &&
                    list.locationToIndex(e.point).let { it >= 0 && list.getCellBounds(it, it).contains(e.point) }
                ) {
                    chooseSelected()
                }
            }
        },
    )
    popup.showUnderneathOf(owner)
    return popup
}
