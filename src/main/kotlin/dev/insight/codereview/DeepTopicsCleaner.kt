package dev.insight.codereview

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import dev.insight.storage.LiveStore
import dev.insight.storage.LiveStoreCleaner

internal class DeepTopicsCleaner : LiveStoreCleaner {
    override val store = LiveStore.DEEP_TOPICS

    override suspend fun clear(project: Project) {
        project.service<DeepTopicsIndex>().clear()
    }
}
