package dev.insight.knowledge

import com.intellij.openapi.components.service
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/** A ledger replaced or removed behind the loaded base (a branch checkout) reaches the base and its subscribers. */
class KnowledgeServiceReloadPlatformTest : BasePlatformTestCase() {
    private lateinit var root: Path
    private lateinit var knowledgeDir: Path
    private val service get() = project.service<KnowledgeService>()

    override fun setUp() {
        super.setUp()
        root = Files.createTempDirectory("knowledge-reload")
        knowledgeDir = root.resolve("knowledge")
        service.useDirectory(knowledgeDir)
        service.reloadDelayMs = 10
    }

    override fun tearDown() {
        try {
            service.useDirectory(null)
            root.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun entry(id: String) = LedgerEntry(1, KnowledgeOp.Add(claim(id, "Claim $id holds.")), "user", 1000, Verdict.Accepted())

    private fun write(path: Path, vararg entries: LedgerEntry) =
        Files.writeString(path, entries.joinToString("") { KnowledgeJson.encodeEntry(it) + "\n" })

    private fun refresh() {
        val dir = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(knowledgeDir) ?: return
        VfsUtil.markDirtyAndRefresh(false, true, true, dir)
    }

    private fun awaitClaims(base: KnowledgeBase, vararg ids: String) {
        PlatformTestUtil.waitWithEventsDispatching(
            "expected claims ${ids.toList()}, have ${base.snapshot().claims.keys}", { base.snapshot().claims.keys.toList() == ids.toList() }, 10)
    }

    fun `test replacement and removal of the ledger reach the loaded base and its listeners`() {
        Files.createDirectories(knowledgeDir)
        val ledger = knowledgeDir.resolve(FileKnowledgeStore.LEDGER_FILE)
        write(ledger, entry("a"))
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(ledger)
        val base = service.base()
        awaitClaims(base, "a")
        var reloads = 0
        base.addListener(object : KnowledgeListener {
            override fun onEntry(entry: LedgerEntry, state: KnowledgeState) {}
            override fun onReload(state: KnowledgeState) { reloads++ }
        })

        write(ledger, entry("b"))
        refresh()
        awaitClaims(base, "b")
        assertSame(base, service.peek())

        Files.delete(ledger)
        refresh()
        awaitClaims(base)
        assertTrue(base.entries().isEmpty())

        write(ledger, entry("c"))
        refresh()
        awaitClaims(base, "c")
        assertEquals(3, reloads)
    }
}
