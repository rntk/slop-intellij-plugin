package dev.insight.settings

import com.intellij.openapi.components.service
import com.intellij.openapi.options.Configurable
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.apilog.ApiTrafficRecording
import dev.insight.storage.ui.CHAT_SETTINGS_ID

/** The lookups that let packages below `settings` reach it. */
@Suppress("ktlint:standard:function-naming")
class ChatSettingsApiTrafficRecordingTest : BasePlatformTestCase() {
    fun `test the recording service follows the chat settings`() {
        val settings = ChatSettings.getInstance()
        val previous = settings.recordApiTraffic
        try {
            listOf(true, false).forEach {
                settings.recordApiTraffic = it
                assertEquals(it, service<ApiTrafficRecording>().recordApiTraffic)
            }
        } finally {
            settings.recordApiTraffic = previous
        }
    }

    fun `test the storage page's settings id is the chat settings page`() {
        val page = Configurable.APPLICATION_CONFIGURABLE.extensionList.single { it.id == CHAT_SETTINGS_ID }
        assertEquals(ChatSettingsConfigurable::class.java.name, page.instanceClass)
    }
}
