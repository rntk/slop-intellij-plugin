# Chats flow

Every interactive chat across the plugin is a session-owned conversation answered one turn at a time over a shared tool loop. Each chat's backend decides its system prompt, pinned context, per-question snapshot, and available read-only tools.

All chats manage the model's context window through a shared budget that balances pinned data, snapshots, conversation history, and in-turn tool rounds. Readers can switch models mid-conversation, keeping the thread intact with replies attributed to the model that wrote them. Readers can also inspect exactly which source and diff content a chat read, through its file trace and source points.

Chat tools are read-only, and because the IDE runs unsandboxed, every tool that touches project files goes through one project sandbox. It confines access to the project directory, including through symlinks, and withholds credentials, keys, VCS/IDE metadata, ignored files, and private Insight data. Review snapshots and context picks apply the same location and credential rules when they read files. Other tools read only the review's captured snapshot.

Entry points for further exploration:

- [ChatSession.kt](../src/main/kotlin/dev/insight/chat/ChatSession.kt) — session conversation lifecycle
- [ToolChat.kt](../src/main/kotlin/dev/insight/agent/ToolChat.kt) — shared tool loop and context management
- [ProjectSandbox.kt](../src/main/kotlin/dev/insight/agent/ProjectSandbox.kt) — the only gate from model-supplied paths to disk
- [FileTrace.kt](../src/main/kotlin/dev/insight/agent/FileTrace.kt) — record of content read by chat tools
