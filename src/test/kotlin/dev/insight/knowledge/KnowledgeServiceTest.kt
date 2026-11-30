package dev.insight.knowledge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KnowledgeServiceTest {
    private val ledger = "/repo/.insight/knowledge/ledger.jsonl"

    @Test fun `paths of the ledger and of the directories above it count`() {
        listOf(ledger, "/repo/.insight/knowledge", "/repo/.insight", "/repo/.insight/", "/repo").forEach {
            assertTrue(it, pathCoversLedger(it, ledger))
        }
    }

    @Test fun `unrelated paths do not count`() {
        listOf("/repo/.insight/knowledge/ledger.jsonl.bak", "/repo/.insight/knowledge2", "/repo/src/Main.kt",
            "/other/.insight/knowledge/ledger.jsonl").forEach {
            assertFalse(it, pathCoversLedger(it, ledger))
        }
    }
}
