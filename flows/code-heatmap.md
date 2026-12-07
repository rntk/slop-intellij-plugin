# Code heatmap flow

The Code heatmap shows where a directory, file, or symbol matches a reader's free-form query. Readers type a question or a description of what they look for; each block of code (a declaration, a window of a long one, or code between declarations) gets a probability of matching from the Decisions API. The source is shown whole, with matching blocks tinted by score and a histogram rail of one bar per block beside its lines.

The document is laid out once and viewed through a camera: zooming, scrolling, and jumping only move the camera, so the content under the pointer stays put and every frame is sharp. Clicking a block brings it to a readable zoom with as little movement as possible and briefly outlines it; Back returns to where the reader was. File headers and labels keep a readable size when zoomed out.

The matches can be exported: the blocks at or above the threshold, best first, copied or saved as Markdown, JSON, or plain paths and lines, so the file can be handed to a code agent as context.

Answers are cached per query while the view is open, so changing the threshold or asking an earlier query again sends no new requests.

Entry points for further exploration:

- [CodeHeatmap.kt](../src/main/kotlin/dev/insight/codereview/CodeHeatmap.kt) — blocks, ordering, and scoring requests
- [CodeHeatmapView.kt](../src/main/kotlin/dev/insight/codereview/CodeHeatmapView.kt) — orchestration and controls
- [CodeHeatmapExport.kt](../src/main/kotlin/dev/insight/codereview/CodeHeatmapExport.kt) — export formats
- [CodeHeatmapDocumentPanel.kt](../src/main/kotlin/dev/insight/review/ui/CodeHeatmapDocumentPanel.kt) — heat over the source and the histogram rail
- [CameraCanvas.kt](../src/main/kotlin/dev/insight/review/ui/CameraCanvas.kt) — camera-based zoom, pan, focus, and Back for document views
