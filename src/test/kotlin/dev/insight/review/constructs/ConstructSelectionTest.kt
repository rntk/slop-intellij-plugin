package dev.insight.review.constructs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConstructSelectionTest {
    private val all = ConstructKind.entries.toSet()

    @Test
    fun `default selection is exactly the error-handling category`() {
        assertEquals(ConstructCategory.ERROR_HANDLING.kinds.toSet(), ConstructKind.DEFAULT_SELECTION)
        assertEquals(CategoryCheckState.CHECKED, categoryCheckState(ConstructCategory.ERROR_HANDLING, ConstructKind.DEFAULT_SELECTION))
        assertEquals(CategoryCheckState.UNCHECKED, categoryCheckState(ConstructCategory.CONTROL_FLOW, ConstructKind.DEFAULT_SELECTION))
        assertEquals("Error handling", constructSelectionSummary(ConstructKind.DEFAULT_SELECTION))
    }

    @Test
    fun `toggling a category checks all its kinds or clears them`() {
        val withControlFlow = toggleCategory(ConstructKind.DEFAULT_SELECTION, ConstructCategory.CONTROL_FLOW)
        assertEquals(ConstructKind.DEFAULT_SELECTION + ConstructCategory.CONTROL_FLOW.kinds, withControlFlow)
        assertEquals("Error handling, Control flow", constructSelectionSummary(withControlFlow))

        val partial = toggleKind(withControlFlow, ConstructKind.LOOP)
        assertEquals(CategoryCheckState.PARTIAL, categoryCheckState(ConstructCategory.CONTROL_FLOW, partial))
        val refilled = toggleCategory(partial, ConstructCategory.CONTROL_FLOW)
        assertEquals(withControlFlow, refilled)

        val cleared = toggleCategory(refilled, ConstructCategory.CONTROL_FLOW)
        assertEquals(ConstructKind.DEFAULT_SELECTION, cleared)
    }

    @Test
    fun `comments category is unchecked by default and toggles its kinds`() {
        assertEquals(CategoryCheckState.UNCHECKED, categoryCheckState(ConstructCategory.COMMENTS, ConstructKind.DEFAULT_SELECTION))
        assertEquals(listOf(ConstructKind.COMMENT, ConstructKind.DOC_COMMENT), ConstructCategory.COMMENTS.kinds)

        val commentsOnly = withCategory(emptySet(), ConstructCategory.COMMENTS, checked = true)
        assertEquals(setOf(ConstructKind.COMMENT, ConstructKind.DOC_COMMENT), commentsOnly)
        assertEquals("Comments", constructSelectionSummary(commentsOnly))
        assertEquals("Comment", constructSelectionSummary(setOf(ConstructKind.COMMENT)))
        assertEquals("Doc comment", constructSelectionSummary(setOf(ConstructKind.DOC_COMMENT)))
    }

    @Test
    fun `summary names all, none, single kinds, and counts mixed selections`() {
        assertEquals("All constructs", constructSelectionSummary(all))
        assertEquals("No constructs", constructSelectionSummary(emptySet()))
        assertEquals("Loop", constructSelectionSummary(setOf(ConstructKind.LOOP)))
        assertEquals("Resources", constructSelectionSummary(setOf(ConstructKind.RESOURCE_SCOPE)))
        assertEquals(
            "3 kinds",
            constructSelectionSummary(setOf(ConstructKind.LOOP, ConstructKind.RETURN, ConstructKind.TRY_CATCH)),
        )
    }

    @Test
    fun `labels carry scan counts including zero`() {
        val counts = mapOf(ConstructKind.LOOP to 12, ConstructKind.RETURN to 3)
        assertEquals("Loop (12)", constructKindLabel(ConstructKind.LOOP, counts))
        assertEquals("Condition (0)", constructKindLabel(ConstructKind.CONDITION, counts))
        assertEquals("Control flow (15)", constructCategoryLabel(ConstructCategory.CONTROL_FLOW, counts))
    }

    @Test
    fun `export labels follow declaration order and are omitted for all kinds`() {
        assertEquals(listOf("Try / Catch", "Loop"), selectedKindLabels(setOf(ConstructKind.LOOP, ConstructKind.TRY_CATCH)))
        assertNull(selectedKindLabels(all))
        assertNull(selectedKindLabels(null))
    }
}
