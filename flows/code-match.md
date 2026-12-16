# Code match flow

Code match lets a reader pick a symbol or piece of code plus an arbitrary query and score blocks in the current scope against it using the Decisions API, displaying the results over the source as a heatmap with a histogram rail.

Code match is a **scoped search** — it searches only the files in the current scope, not the whole project:
- In **Diff Review**, it searches only the changed files in the diff.
- In **Code Review**, it searches all files in the current review scope.
- From the explore context actions for a directory, file, or symbol, it searches that target.

It opens from the **Heatmap** category in the [review shell](review-shell.md) hubs (via the **Code match** subview tile) and from the explore context actions.

Readers can pick a symbol or block from the current scope, capture the current editor selection or line, or paste/edit any snippet, add an arbitrary query, adjust the relevance threshold, jump between matching blocks, use any block as the next match reference, open a docked chat for any symbol/block or histogram bar (with the reference, query, relevance percentage, block code, and read-only project tools in context), and export matching locations.

Entry points for further exploration:

- [CodeMatch.kt](../src/main/kotlin/dev/insight/codereview/CodeMatch.kt) — reference model, scope notice, and Decisions API scoring requests
- [CodeHeatmapChat.kt](../src/main/kotlin/dev/insight/codereview/CodeHeatmapChat.kt) — per-block chat prompt and welcome, shared with the Code heatmap
- [CodeMatchView.kt](../src/main/kotlin/dev/insight/codereview/CodeMatchView.kt) — orchestration, reference picker, query, and controls
- [CodeMatchEditor.kt](../src/main/kotlin/dev/insight/codereview/CodeMatchEditor.kt) — editor tab and target/review loading
- [CodeHeatmapDocumentPanel.kt](../src/main/kotlin/dev/insight/review/ui/CodeHeatmapDocumentPanel.kt) — heat and histogram rail over the source
