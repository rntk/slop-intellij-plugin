package dev.insight.review.errors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConstructSelectionTest {
    private val all = ErrorHandlingKind.entries.toSet()

    @Test
    fun `default selection is exactly the error-handling category`() {
        assertEquals(ConstructCategory.ERROR_HANDLING.kinds.toSet(), ErrorHandlingKind.DEFAULT_SELECTION)
        assertEquals(CategoryCheckState.CHECKED, categoryCheckState(ConstructCategory.ERROR_HANDLING, ErrorHandlingKind.DEFAULT_SELECTION))
        assertEquals(CategoryCheckState.UNCHECKED, categoryCheckState(ConstructCategory.CONTROL_FLOW, ErrorHandlingKind.DEFAULT_SELECTION))
        assertEquals("Error handling", constructSelectionSummary(ErrorHandlingKind.DEFAULT_SELECTION))
    }

    @Test
    fun `toggling a category checks all its kinds or clears them`() {
        val withControlFlow = toggleCategory(ErrorHandlingKind.DEFAULT_SELECTION, ConstructCategory.CONTROL_FLOW)
        assertEquals(ErrorHandlingKind.DEFAULT_SELECTION + ConstructCategory.CONTROL_FLOW.kinds, withControlFlow)
        assertEquals("Error handling, Control flow", constructSelectionSummary(withControlFlow))

        val partial = toggleKind(withControlFlow, ErrorHandlingKind.LOOP)
        assertEquals(CategoryCheckState.PARTIAL, categoryCheckState(ConstructCategory.CONTROL_FLOW, partial))
        val refilled = toggleCategory(partial, ConstructCategory.CONTROL_FLOW)
        assertEquals(withControlFlow, refilled)

        val cleared = toggleCategory(refilled, ConstructCategory.CONTROL_FLOW)
        assertEquals(ErrorHandlingKind.DEFAULT_SELECTION, cleared)
    }

    @Test
    fun `comments category is unchecked by default and toggles its kinds`() {
        assertEquals(CategoryCheckState.UNCHECKED, categoryCheckState(ConstructCategory.COMMENTS, ErrorHandlingKind.DEFAULT_SELECTION))
        assertEquals(listOf(ErrorHandlingKind.COMMENT, ErrorHandlingKind.DOC_COMMENT), ConstructCategory.COMMENTS.kinds)

        val commentsOnly = withCategory(emptySet(), ConstructCategory.COMMENTS, checked = true)
        assertEquals(setOf(ErrorHandlingKind.COMMENT, ErrorHandlingKind.DOC_COMMENT), commentsOnly)
        assertEquals("Comments", constructSelectionSummary(commentsOnly))
        assertEquals("Comment", constructSelectionSummary(setOf(ErrorHandlingKind.COMMENT)))
        assertEquals("Doc comment", constructSelectionSummary(setOf(ErrorHandlingKind.DOC_COMMENT)))
    }

    @Test
    fun `summary names all, none, single kinds, and counts mixed selections`() {
        assertEquals("All constructs", constructSelectionSummary(all))
        assertEquals("No constructs", constructSelectionSummary(emptySet()))
        assertEquals("Loop", constructSelectionSummary(setOf(ErrorHandlingKind.LOOP)))
        assertEquals("Resources", constructSelectionSummary(setOf(ErrorHandlingKind.RESOURCE_SCOPE)))
        assertEquals(
            "3 kinds",
            constructSelectionSummary(setOf(ErrorHandlingKind.LOOP, ErrorHandlingKind.RETURN, ErrorHandlingKind.TRY_CATCH)),
        )
    }

    @Test
    fun `labels carry scan counts including zero`() {
        val counts = mapOf(ErrorHandlingKind.LOOP to 12, ErrorHandlingKind.RETURN to 3)
        assertEquals("Loop (12)", constructKindLabel(ErrorHandlingKind.LOOP, counts))
        assertEquals("Condition (0)", constructKindLabel(ErrorHandlingKind.CONDITION, counts))
        assertEquals("Control flow (15)", constructCategoryLabel(ConstructCategory.CONTROL_FLOW, counts))
    }

    @Test
    fun `export labels follow declaration order and are omitted for all kinds`() {
        assertEquals(listOf("Try / Catch", "Loop"), selectedKindLabels(setOf(ErrorHandlingKind.LOOP, ErrorHandlingKind.TRY_CATCH)))
        assertNull(selectedKindLabels(all))
        assertNull(selectedKindLabels(null))
    }
}
