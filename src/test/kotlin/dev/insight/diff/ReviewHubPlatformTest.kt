package dev.insight.diff

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ui.API_LOGS_TOOL
import dev.insight.review.ui.CANVAS_SESSIONS_TOOL
import dev.insight.review.ui.REPORT_VIEWER_TOOL
import dev.insight.review.ui.ReviewCanvasFile
import dev.insight.review.ui.ReviewHubScreen
import dev.insight.review.ui.WorkbenchToolPages
import dev.insight.settings.ChatSettings

@Suppress("ktlint:standard:function-naming")
class ReviewHubPlatformTest : FileEditorManagerTestCase() {
    fun testHubOverviewShowsOnlyWhileThereIsText() {
        val hub = ReviewHubScreen(project, ReviewVocabulary.DIFF, {})
        try {
            val overviewRow = hub.overview.parent
            assertFalse(overviewRow.isVisible)
            hub.showOverview("A summary of the changes.")
            assertTrue(overviewRow.isVisible)
            hub.showOverview(null)
            assertFalse(overviewRow.isVisible)
        } finally {
            Disposer.dispose(hub)
        }
    }

    fun testHubToolsOpenScopeIndependentPagesInTheEditor() {
        var reportViewerOpened = 0
        val hub = ReviewHubScreen(project, ReviewVocabulary.DIFF, { reportViewerOpened++ })
        val manager = FileEditorManager.getInstance(project)
        try {
            assertEquals(
                listOf("Report viewer", "Canvas sessions", "API logs"),
                hub.toolsGrid.tiles.map { it.title },
            )
            hub.toolsGrid.click(REPORT_VIEWER_TOOL)
            assertEquals(1, reportViewerOpened)

            hub.toolsGrid.click(CANVAS_SESSIONS_TOOL)
            assertTrue(manager.openFiles.any { it is ReviewCanvasFile && it.name == WorkbenchToolPages.CANVAS_SESSIONS_TITLE })
            hub.toolsGrid.click(API_LOGS_TOOL)
            assertTrue(manager.openFiles.any { it is ReviewCanvasFile && it.name == WorkbenchToolPages.API_LOGS_TITLE })

            // Opening a tool again reuses its page.
            hub.toolsGrid.click(CANVAS_SESSIONS_TOOL)
            assertEquals(1, manager.openFiles.count { it.name == WorkbenchToolPages.CANVAS_SESSIONS_TITLE })
        } finally {
            manager.openFiles.filterIsInstance<ReviewCanvasFile>().forEach(manager::closeFile)
            Disposer.dispose(hub)
        }
    }

    fun testClosedToolPageIsReleasedAndRebuiltOnReopen() {
        val pages = WorkbenchToolPages.getInstance(project)
        val manager = FileEditorManager.getInstance(project)

        fun openPage() = manager.openFiles.filterIsInstance<ReviewCanvasFile>().single { it.name == WorkbenchToolPages.API_LOGS_TITLE }
        try {
            pages.openApiLogs()
            val first = openPage()
            manager.closeFile(first)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertFalse("A closed page must be released", first.isValid)
            assertTrue(first.review.isDisposed)

            pages.openApiLogs()
            val second = openPage()
            assertNotSame(first, second)
            assertTrue(second.isValid)
            assertFalse(second.review.isDisposed)
        } finally {
            manager.openFiles.filterIsInstance<ReviewCanvasFile>().forEach(manager::closeFile)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        }
    }

    fun testHubApiLogsCheckboxTogglesAndSyncsRecordingSetting() {
        val settings = ChatSettings.getInstance()
        val previous = settings.recordApiTraffic
        settings.recordApiTraffic = false
        val hub1 = ReviewHubScreen(project, ReviewVocabulary.DIFF, {})
        val hub2 = ReviewHubScreen(project, ReviewVocabulary.CODE, {})
        val manager = FileEditorManager.getInstance(project)
        try {
            assertFalse(hub1.apiLogsRecordCheckBox.isSelected)
            assertFalse(hub2.apiLogsRecordCheckBox.isSelected)

            hub1.apiLogsRecordCheckBox.doClick()
            assertTrue(settings.recordApiTraffic)
            assertTrue(hub1.apiLogsRecordCheckBox.isSelected)
            assertTrue(hub2.apiLogsRecordCheckBox.isSelected)
            assertFalse(manager.openFiles.any { it is ReviewCanvasFile && it.name == WorkbenchToolPages.API_LOGS_TITLE })

            settings.recordApiTraffic = false
            assertFalse(hub1.apiLogsRecordCheckBox.isSelected)
            assertFalse(hub2.apiLogsRecordCheckBox.isSelected)

            Disposer.dispose(hub1)
            settings.recordApiTraffic = true
            assertTrue(hub2.apiLogsRecordCheckBox.isSelected)
        } finally {
            settings.recordApiTraffic = previous
            manager.openFiles.filterIsInstance<ReviewCanvasFile>().forEach(manager::closeFile)
            Disposer.dispose(hub1)
            Disposer.dispose(hub2)
        }
    }
}
