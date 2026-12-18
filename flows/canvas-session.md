# Canvas session flow

A canvas session lets readers explore code as connected cards, starting from a file, directory, linked files, or a comparison. They can follow declarations and usages, inspect source, and ask questions grounded in the path through the code. Any project file—including Markdown or plain text not supported by a language parser or call graph—can also start or be opened on a canvas session, so readers and the assistant can inspect it, chat with it, search from it, and link related files.

Readers can search from selected text and open matching project files or source locations as cards.

A board assistant in a side panel answers questions about the whole session, such as how a function is used. It works as an orchestrator with a compact context: it plans, hands research to subagents (delegate_task) and card chats, shows the results on the board by tracing callers and opening and focusing cards, and replies in a few lines that point at those cards. Its own project reads load only on request and are cut short. The panel picks the orchestrator's model and, separately, the subagents' model (by default the same).

Sessions preserve their layout and conversations for later exploration, and a project-wide list, opened from the Tools section of the review hub, lets readers find and reopen saved sessions. Links in summaries and chat connect the discussion back to code on the canvas or in the editor; sessions can be refreshed as the code changes, or handed off to scoped review views through the [Context Picker](context-picker.md).

Entry points for further exploration:

- [CanvasSessionState.kt](../src/main/kotlin/dev/insight/canvas/CanvasSessionState.kt) — session model and persistence
- [CanvasChainContext.kt](../src/main/kotlin/dev/insight/canvas/CanvasChainContext.kt) — chain context and chat integration
- [CanvasSessionStore.kt](../src/main/kotlin/dev/insight/canvas/CanvasSessionStore.kt) — saved sessions and the sessions list
- [Schematic.kt](../src/main/kotlin/dev/insight/callgraph/Schematic.kt) — source links used by cards
- [CanvasAssistant.kt](../src/main/kotlin/dev/insight/canvas/CanvasAssistant.kt) — the board assistant
