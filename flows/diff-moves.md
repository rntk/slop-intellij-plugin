# Diff moves flow

Diff moves highlights code relocated within a comparison rather than newly written or deleted. It matches runs of lines removed from one changed file that reappear in another, showing how much code moved between files versus what stayed or was removed.

Selecting a move lets reviewers compare the source and destination diffs or inspect the involved files on the wall. Matching is textual and tolerates minor edits, so results are a guide to verify against the source. A selected move can also be checked with the Decisions API, which judges from both sides and their context whether the code really moved; verdicts are kept while the comparison stays the same.

Verification marks only matched lines and includes up to three context lines on either side. Each request contains up to ten blocks and is limited to 240 KiB of encoded JSON. Blocks that exceed this budget on their own are shown as too large to verify, and the remaining blocks are checked normally.

Entry points for further exploration:

- [CodeMoves.kt](../src/main/kotlin/dev/insight/diff/CodeMoves.kt) — finding moved code in a comparison
- [CodeMoveChart.kt](../src/main/kotlin/dev/insight/diff/CodeMoveChart.kt) — the moves chart and its selection
- [CodeMoveVerifier.kt](../src/main/kotlin/dev/insight/diff/CodeMoveVerifier.kt) — checking a move with the Decisions API
