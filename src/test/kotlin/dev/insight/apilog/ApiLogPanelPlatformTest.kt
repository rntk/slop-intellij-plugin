package dev.insight.apilog

import com.google.gson.JsonParser
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import dev.insight.core.ApiTrafficLog
import java.awt.datatransfer.DataFlavor
import java.net.URI
import java.net.http.HttpRequest
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

class ApiLogPanelPlatformTest : BasePlatformTestCase() {
    private val log = ApiTrafficLog("Test")
    private val request = HttpRequest.newBuilder(URI("https://example.test/v1")).build()
    private lateinit var panel: ApiLogPanel
    private val tree get() = UIUtil.findComponentOfType(panel, Tree::class.java)!!
    private val raw get() =
        UIUtil.findComponentsOfType(panel, JBTextArea::class.java).first { area ->
            UIUtil.getParentOfType(ApiLogStructuredView::class.java, area) == null
        }

    private fun await(
        what: String,
        condition: () -> Boolean,
    ) = PlatformTestUtil.waitWithEventsDispatching(what, { condition() }, 30)

    private fun labels() = UIUtil.findComponentsOfType(panel, JLabel::class.java).map { it.text }

    private fun click(text: String) = UIUtil.findComponentsOfType(panel, JButton::class.java).first { it.text == text }.doClick()

    private fun exchangeNode(index: Int) = (tree.model.root as DefaultMutableTreeNode).getChildAt(index) as DefaultMutableTreeNode

    private fun open() {
        panel = ApiLogPanel(project) { log }
        Disposer.register(testRootDisposable, panel)
        await("log not loaded") { tree.emptyText.text == "No Test requests yet" }
    }

    fun testExchangesAreListedNewestFirstAndTheSelectionSurvivesARefresh() {
        val first = log.begin(request, """{"messages":[{"role":"user","content":"hi"}]}""", 0)
        first.fail(IllegalStateException("boom"))
        open()
        assertTrue("1 requests, 1 failed" in labels())
        assertEquals(2, exchangeNode(0).childCount)

        val responseNode = exchangeNode(0).getChildAt(1) as DefaultMutableTreeNode
        tree.expandPath(TreePath(exchangeNode(0).path))
        tree.selectionPath = TreePath(responseNode.path)
        await("raw text not shown") { "boom" in raw.text }
        assertTrue("#1 Response" in labels())

        log.begin(request, "{}", 0)
        await("new exchange not listed") { "2 requests, 1 failed" in labels() }
        // A pending exchange has no response node yet.
        assertEquals(1, exchangeNode(0).childCount)
        assertTrue(tree.isExpanded(TreePath(exchangeNode(1).path)))
        assertEquals(exchangeNode(1).getChildAt(1), tree.lastSelectedPathComponent)

        tree.selectionPath = TreePath(exchangeNode(1).path)
        await("exchange not selected") { "#1 Request and response" in labels() }
        log.begin(request, "{}", 0)
        await("third exchange not listed") { "3 requests, 1 failed" in labels() }
        assertEquals(exchangeNode(2), tree.lastSelectedPathComponent)

        tree.clearSelection()
        assertTrue("Select a request" in labels())
        assertEquals("", raw.text)
    }

    fun testButtonsExpandCollapseAndCopy() {
        log.begin(request, "{}", 0)
        log.begin(request, "{}", 0)
        open()
        click("Expand all")
        assertTrue(tree.isExpanded(TreePath(exchangeNode(1).path)))
        click("Collapse all")
        assertFalse(tree.isExpanded(TreePath(exchangeNode(1).path)))

        fun clipboard() = CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor).orEmpty()

        fun copiedIds() =
            runCatching {
                JsonParser.parseString(clipboard()).asJsonArray.map { it.asJsonObject.get("id").asInt }
            }.getOrNull()
        click("Copy all")
        await("log not copied") { copiedIds() == listOf(1, 2) }

        tree.selectionPath = TreePath(exchangeNode(0).path)
        click("Copy as JSON")
        await("exchange not copied") { copiedIds() == listOf(2) }
        await("raw text not shown") { raw.text.isNotEmpty() }
        click("Copy raw")
        assertEquals(raw.text, clipboard())
    }

    fun testARendererRowDescribesEachNode() {
        log.begin(request, """{"questions":{"safe":{}}}""", 2).fail(IllegalStateException("boom"))
        open()
        val node = exchangeNode(0)

        fun rendered(value: DefaultMutableTreeNode) =
            tree.cellRenderer.getTreeCellRendererComponent(tree, value, false, false, false, 0, false).toString()
        assertTrue(rendered(node), rendered(node).contains("ERR") && rendered(node).contains("retry 2"))
        assertTrue(rendered(node).contains("questions: safe"))
        assertTrue(rendered(node.getChildAt(0) as DefaultMutableTreeNode).contains("Request  GET"))
        assertTrue(rendered(node.getChildAt(1) as DefaultMutableTreeNode).contains("boom"))
    }
}
