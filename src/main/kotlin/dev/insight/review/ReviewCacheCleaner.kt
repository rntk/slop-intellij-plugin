package dev.insight.review

import com.intellij.openapi.project.Project
import dev.insight.storage.LiveStore
import dev.insight.storage.LiveStoreCleaner

internal class ReviewCacheCleaner : LiveStoreCleaner {
    override val store = LiveStore.REVIEW_CACHE

    override suspend fun clear(project: Project) {
        ReviewDiskCache.forProject(project).clear()
    }
}
