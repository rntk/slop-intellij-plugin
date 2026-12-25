package dev.insight.storage

import com.intellij.openapi.components.service
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.core.runWithEvents
import dev.insight.enrichment.EnrichmentService
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

@Suppress("ktlint:standard:function-naming")
class LiveStoreCleanerPlatformTest : BasePlatformTestCase() {
    fun `test every live store has one registered cleaner`() {
        assertEquals(
            LiveStore.entries.toList(),
            LiveStoreCleaner.EP_NAME.extensionList
                .map { it.store }
                .sorted(),
        )
    }

    fun `test data of an open project is cleared through its live store`() =
        withOtherProjectReport { systemDir, scanned ->
            val live = project.service<EnrichmentService>().reportPath
            Files.createDirectories(live.parent)
            Files.writeString(live, "report")

            delete(systemDir)

            assertFalse(Files.exists(live))
            assertTrue("The live store owns the deletion", Files.exists(scanned))
        }

    fun `test a missing cleaner fails instead of reporting success`() =
        withOtherProjectReport { systemDir, scanned ->
            ExtensionTestUtil.maskExtensions(LiveStoreCleaner.EP_NAME, emptyList(), testRootDisposable)

            val failure = runCatching { delete(systemDir) }.exceptionOrNull()

            assertTrue("$failure", failure is IllegalStateException)
            assertTrue(Files.exists(scanned))
        }

    /** A report file of another project under a temporary system directory; that project counts as open on delete. */
    private fun withOtherProjectReport(action: suspend (systemDir: Path, report: Path) -> Unit) {
        val systemDir = Files.createTempDirectory("live-store")
        try {
            val report = InsightPaths.enrichmentReportFile(systemDir, "opened")
            Files.createDirectories(report.parent)
            Files.writeString(report, "report")
            runWithEvents { action(systemDir, report) }
        } finally {
            clearDirectory(systemDir)
        }
    }

    @Throws(IOException::class)
    private suspend fun delete(systemDir: Path) {
        val item = scanOtherProjectsDiskData(systemDir, null, emptyMap()).single()
        item.delete!!.delete(StorageContext(null, systemDir, emptyMap()) { project })
    }
}
