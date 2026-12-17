# Canvas session flow

A canvas session lets readers explore code as connected cards, starting from a file, directory, linked files, or a comparison. They can follow declarations and usages, inspect source, and ask questions grounded in the path through the code.

Readers can search from selected text and open matching project files or source locations as cards.

Sessions preserve their layout and conversations for later exploration, and a project-wide list, opened from the Tools section of the review hub, lets readers find and reopen saved sessions. Links in summaries and chat connect the discussion back to code on the canvas or in the editor; sessions can be refreshed as the code changes, or handed off to scoped review views through the [Context Picker](context-picker.md).

Entry points for further exploration:

- [CanvasSessionState.kt](../src/main/kotlin/dev/insight/canvas/CanvasSessionState.kt) — session model and persistence
- [CanvasChainContext.kt](../src/main/kotlin/dev/insight/canvas/CanvasChainContext.kt) — chain context and chat integration
- [CanvasSessionStore.kt](../src/main/kotlin/dev/insight/canvas/CanvasSessionStore.kt) — saved sessions and the sessions list
- [Schematic.kt](../src/main/kotlin/dev/insight/callgraph/Schematic.kt) — source links used by cards
