# Diff overview flow

Open **Diff overview** from the [**Words**](diff-words.md) category tab in Diff Review (or via the Diff overview destination) to open it in its own editor tab. It brings together removed and added vocabulary, overall line change balance, and how much of the vocabulary shifted between sides, helping reviewers spot themes and open the affected file diffs. It uses the same file or folder scope as Word changes and Constructs.

Entry points for further exploration:

- [DiffReviewWorkspace.kt](../src/main/kotlin/dev/insight/diff/DiffReviewWorkspace.kt) — how the overview fits into a review
- [DiffOverviewChart.kt](../src/main/kotlin/dev/insight/diff/DiffOverviewChart.kt) — overview display and navigation to diffs
