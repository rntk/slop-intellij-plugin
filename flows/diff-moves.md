# Diff moves flow

Diff moves highlights code relocated within a comparison rather than newly written or deleted. It matches runs of lines removed from one changed file that reappear in another, showing how much code moved between files versus what stayed or was removed.

Selecting a move lets reviewers compare the source and destination diffs beside the chart, both scrolled to the moved code, with an adjustable split between them, or inspect the involved files on the wall. Selecting what stayed or was removed opens the source file at that code. Reviewers can also switch to show only unviewed files, hiding moves involving viewed files. Matching is textual and tolerates minor edits, so results are a guide to verify against the source. A selected move can also be checked with the Decisions API, which judges from both sides and their context whether the code really moved; verdicts are kept while the comparison stays the same. When a move has multiple blocks, the selected block's verdict and percentage are shown beside the block selector as well as in the dropdown list.

From the Context picker, opening review moves for a file shows moves into and out of that file. If it has no moves, the view names the file in its empty message. Choose **All files** to return to the comparison.

Verification marks only matched lines and includes up to three context lines on either side. Blocks are sent in batches sized to the input limits of the configured Decisions backend. Blocks that exceed these limits on their own are shown as too large to verify, and the remaining blocks are checked normally.

Entry points for further exploration:

- [CodeMoves.kt](../src/main/kotlin/dev/insight/diff/CodeMoves.kt) — finding moved code in a comparison
- [CodeMoveChart.kt](../src/main/kotlin/dev/insight/diff/CodeMoveChart.kt) — the moves chart and its selection
- [CodeMoveVerifier.kt](../src/main/kotlin/dev/insight/diff/CodeMoveVerifier.kt) — checking a move with the Decisions API
