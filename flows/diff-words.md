# Words diff flow

The Words hub tile in Diff Review opens a category tab with tiles for **Word changes**, [**Diff overview**](diff-overview.md), and **Constructs**. Clicking any subview tile opens that presentation in its own editor tab without a View selector in the control panel, sharing the same file or folder scope. Selecting a word or construct opens the changed files where it appears, using counts from the review snapshot.

Entry points for further exploration:

- [DiffReviewWorkspace.kt](../src/main/kotlin/dev/insight/diff/DiffReviewWorkspace.kt) — opens the Words view in a review
- [WordChangeChart.kt](../src/main/kotlin/dev/insight/diff/WordChangeChart.kt) — counts and presents changed words
