# Words diff flow

The Words view in Diff Review lets readers switch between word-level changes, [**Diff overview**](diff-overview.md), and source constructs within the same file or folder scope. Selecting a word or construct opens the changed files where it appears, using counts from the review snapshot.

Entry points for further exploration:

- [DiffReviewWorkspace.kt](../src/main/kotlin/dev/insight/diff/DiffReviewWorkspace.kt) — opens the Words view in a review
- [WordChangeChart.kt](../src/main/kotlin/dev/insight/diff/WordChangeChart.kt) — counts and presents changed words
