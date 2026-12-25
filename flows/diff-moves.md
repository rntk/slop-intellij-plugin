# Diff moves flow

Diff moves highlights code relocated within a comparison rather than newly written or deleted. It matches runs of lines removed from one changed file that reappear in another, showing how much code moved between files versus what stayed or was removed.

In Diff Review, the **Moves** hub tile opens a category tab with two views, each in its own editor tab. **Chart** shows where each file's code went. **Document** is for reading a move closely: a source file's diff sits beside the diffs of the files its code went to, with links between the moved blocks. Resting the pointer on a move highlights it on both sides; scrolling or passing over moves does not.

In Chart, selecting a move lets reviewers compare the source and destination diffs beside the chart, both scrolled to the moved code, with an adjustable split between them, inspect the involved files on the wall, or continue in Document at the same move. Selecting what stayed or was removed opens the source file at that code. Reviewers can also switch to show only unviewed files, hiding moves involving viewed files. Matching is textual and tolerates minor edits, so results are a guide to verify against the source. A selected move can also be checked with the Decisions API, which judges from both sides and their context whether the code really moved; verdicts are kept while the comparison stays the same. When a move has multiple blocks, the selected block's verdict and percentage are shown beside the block selector as well as in the dropdown list. Document can verify all moves of the shown file at once: each link carries its percentage, and the selected move's verdict is shown in the toolbar. Both views share their verdicts.

The Context picker can open either view for a file. Chart shows moves into and out of that file; choose **All files** to return to the comparison. Document shows the file as the source of its moves or, if its code only arrived from elsewhere, opens the main file it came from at the moved code. If the file has no moves, both views name it in their empty message.

Verification marks only matched lines and includes up to three context lines on either side. Blocks are sent in batches sized to the input limits of the configured Decisions backend. Blocks that exceed these limits on their own are shown as too large to verify, and the remaining blocks are checked normally.

Entry points for further exploration:

- [CodeMoves.kt](../src/main/kotlin/dev/insight/diff/CodeMoves.kt) — finding moved code in a comparison
- [CodeMoveChart.kt](../src/main/kotlin/dev/insight/diff/CodeMoveChart.kt) — the moves chart and its selection
- [MovesDocumentPanel.kt](../src/main/kotlin/dev/insight/diff/MovesDocumentPanel.kt) — the side-by-side Document view
- [CodeMoveVerifier.kt](../src/main/kotlin/dev/insight/diff/CodeMoveVerifier.kt) — checking a move with the Decisions API
