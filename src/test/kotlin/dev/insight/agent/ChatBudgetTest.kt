package dev.insight.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatBudgetTest {
    @Test fun `shares of the window leave room for the policy question and tool rounds`() {
        for (profile in ChatProfile.values()) {
            for (context in listOf(8_000, 64_000, 160_000, 800_000)) {
                val budget = ChatBudget.of(profile, context)
                assertEquals(context, budget.contextChars)
                assertTrue(budget.historyChars + budget.pinnedChars + budget.snapshotChars <= context * 4 / 5)
                assertTrue(budget.pinnedChars > budget.snapshotChars)
                assertTrue(budget.toolResultChars <= ChatBudget.MAX_TOOL_RESULT_CHARS && budget.toolResultChars <= context / 4)
            }
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `shares exceeding the context are rejected`() {
        ChatBudget.of(ChatProfile.FOCUSED, 1_000).copy(historyChars = 900)
    }
}
