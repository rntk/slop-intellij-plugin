package dev.insight.review.ui

import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.SourceSide
import dev.insight.context.ContextData
import dev.insight.context.ContextScopeKind
import dev.insight.review.ReviewCodeLocation

class ReviewCodePickTest : BasePlatformTestCase() {
    fun testSelectedLinesOfCapturedSourceAreTheFirstScopeOnTheirSide() {
        val text = "one\ntwo\nthree\nfour\n"
        val location = ReviewCodeLocation("src/Gone.txt", text, 2, 0, side = SourceSide.BEFORE)

        val pick = ReviewCodeNavigation.buildContextPick(project, location, ContextData(), 2..3)!!

        val selection = pick.candidates.first()
        assertEquals(ContextScopeKind.SELECTION, selection.kind)
        assertEquals("two\nthree", selection.text)
        assertEquals(2..3, selection.lines)
        assertEquals("src/Gone.txt", selection.path)
        assertTrue(pick.candidates.size > 1)
        assertEquals(List(pick.candidates.size) { SourceSide.BEFORE }, pick.candidates.map { it.side })
    }

    fun testNavigationActionsAreDisabledWithoutAProject() {
        val location = ReviewCodeLocation("src/A.txt", "a\n", 1, 0)
        for (action in ReviewCodeNavigation.actions(null) { location }) {
            val event = TestActionEvent.createTestEvent(action)
            action.update(event)
            assertFalse(event.presentation.isEnabled)
        }
    }
}
