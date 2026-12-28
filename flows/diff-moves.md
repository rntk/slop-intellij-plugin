# Diff moves flow

Diff moves highlights code relocated within a comparison rather than newly written or deleted. It matches runs of lines removed from one changed file that reappear in another, showing how much code moved between files versus what stayed or was removed.

In Diff Review, the **Moves** hub tile opens a category tab with two views, each in its own editor tab. **Chart** shows where each file's code went. **Document** keeps the selected file's diff on the left, with each related file shown once on the right. Teal ribbons point left for incoming code and violet ribbons point right for outgoing code. One arrowhead on each ribbon points to where the code arrived, including when two files exchanged code; it moves to the ribbon's other end when a chip for an off-screen block covers that one, and gives way to more important moves where links are crowded. Pills on ribbons show only verdicts. Next and Previous, also on Tab and Shift+Tab, follow the selected file's diff from top to bottom. Resting the pointer on a move highlights it on both sides. Scrolling or passing over moves leaves the highlight unchanged.

In Chart, selecting a move lets reviewers compare the source and destination diffs beside the chart, both scrolled to the moved code, with an adjustable split between them, inspect the involved files on the wall, or continue in Document at the same move. Selecting what stayed or was removed opens the source file at that code. Reviewers can also switch to show only unviewed files, hiding moves involving viewed files. Matching is textual and tolerates minor edits, so results are a guide to verify against the source. A selected move can also be checked with the Decisions API, which judges from both sides and their context whether the code really moved; verdicts are kept while the comparison stays the same. When a move has multiple blocks, the selected block's verdict and percentage are shown beside the block selector as well as in the dropdown list. Document can verify all moves of the shown file at once: each link carries its percentage, and the selected move's verdict is shown in the toolbar. Both views share their verdicts.

In both views, files can be marked as viewed one by one or all shown files at once. The marks are shared with the rest of the review.

The Context picker can open either view for a file. Chart shows moves into and out of that file; choose **All files** to return to the comparison. Document opens the requested file on the left and shows all moves into and out of it. The **File** selector includes every file involved in a move. If the file has no moves, both views name it in their empty message.

Verification marks only matched lines and includes up to three context lines on either side. Blocks are sent in batches sized to the input limits of the configured Decisions backend. Blocks that exceed these limits on their own are shown as too large to verify, and the remaining blocks are checked normally.

Entry points for further exploration:

- [CodeMoves.kt](../src/main/kotlin/dev/insight/diff/CodeMoves.kt) — finding moved code in a comparison
- [CodeMoveChart.kt](../src/main/kotlin/dev/insight/diff/CodeMoveChart.kt) — the moves chart and its selection
- [MovesDocumentPanel.kt](../src/main/kotlin/dev/insight/diff/MovesDocumentPanel.kt) — the side-by-side Document view
- [CodeMoveVerifier.kt](../src/main/kotlin/dev/insight/diff/CodeMoveVerifier.kt) — checking a move with the Decisions API
