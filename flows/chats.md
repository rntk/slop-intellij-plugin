# Chats flow

Every interactive chat across the plugin is a session-owned conversation answered one turn at a time over a shared tool loop. Each chat's backend decides its system prompt, pinned context, per-question snapshot, and available read-only tools.

All chats manage the model's context window through a shared budget that balances pinned data, snapshots, conversation history, and in-turn tool rounds. Readers can switch models mid-conversation, keeping the thread intact with replies attributed to the model that wrote them. Readers can also inspect exactly which source and diff content a chat read, through its file trace and source points.

Entry points for further exploration:

- [ChatSession.kt](../src/main/kotlin/dev/insight/chat/ChatSession.kt) — session conversation lifecycle
- [ToolChat.kt](../src/main/kotlin/dev/insight/agent/ToolChat.kt) — shared tool loop and context management
- [FileTrace.kt](../src/main/kotlin/dev/insight/agent/FileTrace.kt) — record of content read by chat tools
