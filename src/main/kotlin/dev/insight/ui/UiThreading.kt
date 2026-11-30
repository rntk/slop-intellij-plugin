package dev.insight.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.util.concurrency.annotations.RequiresEdt

/** Runs an EDT callback immediately under write intent, including from unlocked Swing events. */
@RequiresEdt
internal fun runOnEdtWithWriteIntent(action: Runnable) {
    ApplicationManager.getApplication().assertIsDispatchThread()
    WriteIntentReadAction.run(action)
}
