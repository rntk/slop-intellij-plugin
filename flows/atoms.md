# Atoms flow

Atoms is a Code Review and Diff Review view for progressive disclosure. It breaks a review into small units—individual diff change blocks and source declarations—and merges tightly connected neighbours so each unit gets a brief summary linked to its exact lines.

Built on the [Document](document.md) layout, it pairs a wall of atom summaries with a topic or group rail and inline source or diff previews. Readers can narrow the view via the [context picker](context-picker.md), mark atoms or files as viewed, and start scoped [chats](chats.md) at any level.

Once atom groups are available, **Generate Atom Topics** classifies each hunk, declaration, or merged group in the current scope. The classifier can reuse a matching file topic or an existing atom topic. Choosing **Atom Topics** in the rail selector, next to Topics and Grouping, shows topic cards beside the atoms they label instead of whole files. Neighbouring atoms that share a topic level share a card. Saved labels follow unchanged groups when their lines move, and a later run fills in groups that still need labels.

Entry points for further exploration:

- [AtomSummaryWorkflow.kt](../src/main/kotlin/dev/insight/review/atoms/AtomSummaryWorkflow.kt) — merging and summarizing atoms
- [AtomsPanel.kt](../src/main/kotlin/dev/insight/review/ui/AtomsPanel.kt) — document layout of the view
- [AtomsCanvasCard.kt](../src/main/kotlin/dev/insight/review/ui/AtomsCanvasCard.kt) — the Atoms page
- [AtomChats.kt](../src/main/kotlin/dev/insight/review/ui/AtomChats.kt) — scoped Atoms chat UI and context
