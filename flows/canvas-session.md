# Canvas session flow

A canvas session lets readers explore code as connected cards, starting from a file, directory, linked files, or a comparison. They can follow declarations and usages, inspect source, and ask questions grounded in the path through the code.

Sessions preserve their layout and conversations for later exploration. Links in summaries and chat connect the discussion back to code on the canvas or in the editor; sessions can be refreshed as the code changes.

From a card, its source pane, or the breadcrumb trail, **Context…** opens the [Context Picker](context-picker.md) for the card, its walk (files visited from the root to that card), or the whole canvas graph, allowing readers to open them in Topics, [Deep Topics](deep-topics.md), [Atoms](atoms.md), [Constructs](errors-handling.md), or other views. When opened as a fixed file-set review, those views reuse saved results and offer generation for missing topics and file summaries.

Entry points for further exploration:

- [CanvasSessionState.kt](../src/main/kotlin/dev/insight/canvas/CanvasSessionState.kt) — session model and persistence
- [CanvasChainContext.kt](../src/main/kotlin/dev/insight/canvas/CanvasChainContext.kt) — chain context and chat integration
- [Schematic.kt](../src/main/kotlin/dev/insight/callgraph/Schematic.kt) — source links used by cards
