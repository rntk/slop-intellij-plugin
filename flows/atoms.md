# Atoms flow

Atoms is a Code Review and Diff Review view for progressive disclosure. It breaks a review into small units—individual diff change blocks and source declarations—and merges tightly connected neighbours so each unit gets a brief summary linked to its exact lines.

Built on the [Document](document.md) layout, it pairs a wall of atom summaries with a topic or group rail and inline source or diff previews. Readers can narrow the view via the [context picker](context-picker.md), mark atoms or files as viewed, and start scoped [chats](chats.md) at any level.

Entry points for further exploration:

- [AtomSummaryWorkflow.kt](../src/main/kotlin/dev/insight/review/atoms/AtomSummaryWorkflow.kt) — merging and summarizing atoms
- [AtomsPanel.kt](../src/main/kotlin/dev/insight/review/ui/AtomsPanel.kt) — document layout of the view
- [AtomsCanvasCard.kt](../src/main/kotlin/dev/insight/review/ui/AtomsCanvasCard.kt) — the Atoms page
- [AtomChats.kt](../src/main/kotlin/dev/insight/review/ui/AtomChats.kt) — scoped Atoms chat UI and context
