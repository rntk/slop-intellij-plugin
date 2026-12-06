package dev.insight.knowledge

import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.StandardOpenOption.APPEND

class KnowledgeLedgerTest {
    @get:Rule val temp = TemporaryFolder()
    private val claim = Claim("c-1", "The parser retains the input order.", ClaimLevel.FILE, ClaimOrigin.GENERATED, "src", emptyList())

    @Test fun `reload preserves the last valid view and clears the error after repair`() =
        runBlockingWithTimeout {
            val store = FileKnowledgeStore(temp.root.toPath())
            val base = KnowledgeBase(store, RatchetGuard(null))
            base.submit(KnowledgeOp.Add(claim), "user")
            val good = Files.readString(store.file)
            val view = base.snapshot()
            val version = base.version
            var notifications = 0
            base.addListener(
                object : KnowledgeListener {
                    override fun onEntry(
                        entry: LedgerEntry,
                        state: KnowledgeState,
                    ) = Unit

                    override fun onReloadFailed() {
                        notifications++
                    }

                    override fun onReload(state: KnowledgeState) {
                        notifications++
                    }
                },
            )
            store.append(LedgerEntry(2, KnowledgeOp.MarkSuspect("missing", "Edited"), "user", 0, Verdict.Accepted()))
            assertTrue(runCatching { base.reload() }.exceptionOrNull() is KnowledgeStoreException)
            assertTrue(base.reloadError.orEmpty().contains("sequence 2"))
            assertSame(view, base.snapshot())
            assertEquals(version, base.version)
            assertEquals(1, notifications)
            assertTrue(
                runCatching { base.submit(KnowledgeOp.MarkSuspect(claim.id, "Changed"), "user") }
                    .exceptionOrNull() is KnowledgeStoreException,
            )
            assertEquals(2, store.load().size)

            Files.writeString(store.file, good)
            assertFalse(base.reload())
            assertNull(base.reloadError)
            assertEquals(2, notifications)
        }

    @Test fun `an invalid ledger stays readable without the entry but refuses appends until repaired`() =
        runBlockingWithTimeout {
            val store = FileKnowledgeStore(temp.root.toPath())
            store.append(LedgerEntry(1, KnowledgeOp.Add(claim), "user", 0, Verdict.Accepted()))
            val good = Files.readString(store.file)
            store.append(LedgerEntry(2, KnowledgeOp.MarkSuspect("missing", "Edited"), "user", 0, Verdict.Accepted()))

            val base = KnowledgeBase(store, RatchetGuard(null))
            assertEquals(setOf(claim.id), base.snapshot().claims.keys)
            assertTrue(base.reloadError.orEmpty().contains("sequence 2"))
            assertTrue(
                runCatching { base.submit(KnowledgeOp.MarkSuspect(claim.id, "Changed"), "user") }
                    .exceptionOrNull() is KnowledgeStoreException,
            )
            assertEquals(2, store.load().size)
            assertTrue(runCatching { base.reload() }.exceptionOrNull() is KnowledgeStoreException)
            assertNotNull(base.reloadError)

            Files.writeString(store.file, good)
            assertTrue(base.reload())
            assertNull(base.reloadError)
            base.submit(KnowledgeOp.MarkSuspect(claim.id, "Changed"), "user")
            assertEquals(2, store.load().size)
        }

    @Test fun `read-only loading preserves torn appends and write loading only repairs incomplete JSON`() {
        val store = FileKnowledgeStore(temp.root.toPath())
        val entry = LedgerEntry(1, KnowledgeOp.Add(claim), "user", 0, Verdict.Accepted())
        store.append(entry)
        val good = Files.readString(store.file)

        Files.writeString(store.file, "{\"seq\":2,", APPEND)
        assertThrows(KnowledgeStoreException::class.java) { store.loadReadOnly() }
        assertEquals(good + "{\"seq\":2,", Files.readString(store.file))
        assertEquals(listOf(entry), store.load())
        assertEquals(good, Files.readString(store.file))

        for (bad in listOf("{\n", "{\"seq\":2}")) {
            Files.writeString(store.file, good + bad)
            assertThrows(KnowledgeStoreException::class.java) { store.load() }
            assertEquals(good + bad, Files.readString(store.file))
        }
    }
}
