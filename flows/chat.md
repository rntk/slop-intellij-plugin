# Chat flow

Insight Chat is a read-only guide to the open project, opened from the Code Review or Diff Review shell rather than a separate IDE tool window. A user asks a question, and the assistant explores relevant project context before responding; it does not modify project source.

Entry points for further exploration:

- [ChatService.kt](../src/main/kotlin/dev/insight/chat/ChatService.kt) — conversation flow
- [ChatPanel.kt](../src/main/kotlin/dev/insight/chat/ChatPanel.kt) — chat interface
