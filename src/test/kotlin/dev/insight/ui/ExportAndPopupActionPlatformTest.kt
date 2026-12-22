package dev.insight.ui

import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.datatransfer.DataFlavor
import java.nio.file.Files

class ExportAndPopupActionPlatformTest : BasePlatformTestCase() {
    private val shown = mutableListOf<Notification>()

    override fun setUp() {
        super.setUp()
        project.messageBus.connect(testRootDisposable).subscribe(
            Notifications.TOPIC,
            object : Notifications {
                override fun notify(notification: Notification) {
                    shown += notification
                }
            },
        )
    }

    private fun awaitNotification(): Notification {
        PlatformTestUtil.waitWithEventsDispatching("No notification", { shown.isNotEmpty() }, 30)
        return shown.removeFirst()
    }

    fun testCopyTextPutsItOnTheClipboard() {
        copyText("a_b\nc")
        assertEquals("a_b\nc", CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor))
    }

    fun testExportWritesTheFileAndReportsTheOutcome() {
        val directory = Files.createTempDirectory("export")
        try {
            val target = directory.resolve("report.md")
            writeExportFile(project, logger<ExportAndPopupActionPlatformTest>(), "Export", target, "content", "Saved it")
            val saved = awaitNotification()
            assertEquals("Saved it", saved.content)
            assertEquals(NotificationType.INFORMATION, saved.type)
            assertEquals("content", Files.readString(target))

            val missing = directory.resolve("no-such-directory/report.md")
            writeExportFile(project, logger<ExportAndPopupActionPlatformTest>(), "Export", missing, "content", "Saved it")
            val failed = awaitNotification()
            assertEquals(NotificationType.ERROR, failed.type)
            assertTrue(failed.content, failed.content.startsWith("Could not save report.md: "))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    fun testPopupActionKeepsUnderscoresAndItsEnabledState() {
        var performed = 0
        val action = popupAction("my_file.kt", "Open it", enabled = false) { performed++ }
        assertEquals("my_file.kt", action.templatePresentation.text)
        assertEquals("Open it", action.templatePresentation.description)
        val event = TestActionEvent.createTestEvent()
        action.update(event)
        assertFalse(event.presentation.isEnabled)
        action.actionPerformed(event)
        assertEquals(1, performed)
    }
}
