package dev.insight.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.runInEdtAndWait
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Test

class CredentialProgressTest {
    companion object {
        @ClassRule
        @JvmField
        val application = ApplicationRule()
    }

    @Test
    fun testCredentialOperationRunsOffEdt() =
        runInEdtAndWait {
            assertTrue(ApplicationManager.getApplication().isDispatchThread)
            var operationWasOnEdt = true
            withCredentialProgress("Testing credential operation") {
                operationWasOnEdt = ApplicationManager.getApplication().isDispatchThread
            }
            assertFalse(operationWasOnEdt)
        }
}
