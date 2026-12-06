# Code heatmap flow

The Code heatmap shows where a directory, file, or symbol matches a reader's free-form query. Readers type a question or a description of what they look for; each block of code (a declaration, a window of a long one, or code between declarations) gets a probability of matching from the Decisions API. The source is shown whole, with matching blocks tinted by score and a histogram rail of one bar per block beside its lines. The document zooms and scrolls like the Deep topics Document view, and readers can jump between the best matches.

Answers are cached per query while the view is open, so changing the threshold or asking an earlier query again sends no new requests.

Entry points for further exploration:

- [CodeHeatmap.kt](../src/main/kotlin/dev/insight/codereview/CodeHeatmap.kt) — blocks, ordering, and scoring requests
- [CodeHeatmapView.kt](../src/main/kotlin/dev/insight/codereview/CodeHeatmapView.kt) — orchestration and controls
- [CodeHeatmapDocumentPanel.kt](../src/main/kotlin/dev/insight/review/ui/CodeHeatmapDocumentPanel.kt) — heat over the source and the histogram rail
