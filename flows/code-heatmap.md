# Code heatmap flow

The Code heatmap shows where a directory, file, or symbol matches a reader's free-form query. Readers describe what they are looking for, and code blocks are scored for relevance and highlighted over the source in a camera-navigable document view.

It opens from the explore context actions for a directory, file, or symbol, and from the **Heatmap** category in the [review shell](review-shell.md) hubs, whose **Heatmap** subview tile opens the Code heatmap scoped to the review's files: the whole scope in Code Review, only the changed files in Diff Review. The same category also hosts [Code match](code-match.md) for scoped matching against a picked symbol or code snippet plus a query.

Readers can adjust the relevance threshold, jump between matching blocks, and export matching locations for further exploration or agent context.

Entry points for further exploration:

- [CodeHeatmap.kt](../src/main/kotlin/dev/insight/codereview/CodeHeatmap.kt) — blocks, ordering, and scoring requests
- [CodeHeatmapView.kt](../src/main/kotlin/dev/insight/codereview/CodeHeatmapView.kt) — orchestration and controls
- [CodeHeatmapDocumentPanel.kt](../src/main/kotlin/dev/insight/review/ui/CodeHeatmapDocumentPanel.kt) — heat over the source
