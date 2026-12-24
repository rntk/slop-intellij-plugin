# Code heatmap flow

The Code heatmap shows where a directory, file, or symbol matches a reader's free-form query. Readers describe what they are looking for, and code blocks are scored for relevance and highlighted over the source in a camera-navigable document view.

It opens from the explore context actions for a directory, file, or symbol, and from the **Heatmap** category in the [review shell](review-shell.md) hubs, whose **Heatmap** subview tile opens the Code heatmap scoped to the review's files: the whole scope in Code Review, only the changed files in Diff Review. The same category also hosts [Code match](code-match.md) for scoped matching against a picked symbol or code snippet plus a query.

Files share one code column sized to fit nearly all lines, up to a cap; the few files with wider lines scroll horizontally on their own (shift-wheel or the file's scrollbar), so one outlier cannot distort the whole view.

Readers can adjust the relevance threshold, jump between matching blocks, open a docked chat for any symbol/block or histogram bar (with the query, relevance percentage, block code, and read-only project tools in context), and export matching locations for further exploration or agent context.

Entry points for further exploration:

- [CodeHeatmap.kt](../src/main/kotlin/dev/insight/codereview/CodeHeatmap.kt) — blocks, ordering, and scoring requests
- [CodeHeatmapChat.kt](../src/main/kotlin/dev/insight/codereview/CodeHeatmapChat.kt) — per-block chat prompt, welcome, and LLM backend
- [CodeHeatmapView.kt](../src/main/kotlin/dev/insight/codereview/CodeHeatmapView.kt) — query input
- [HeatRun.kt](../src/main/kotlin/dev/insight/codereview/HeatRun.kt) — extraction, scoring, and hit state, shared by the Code heatmap and Code match
- [HeatBoard.kt](../src/main/kotlin/dev/insight/codereview/HeatBoard.kt) — shared document, threshold, sort, export, and status controls
- [HeatChatPane.kt](../src/main/kotlin/dev/insight/codereview/HeatChatPane.kt) — shared docked block chats
- [CodeHeatmapDocumentPanel.kt](../src/main/kotlin/dev/insight/review/ui/CodeHeatmapDocumentPanel.kt) — heat over the source
