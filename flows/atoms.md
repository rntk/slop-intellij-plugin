# Atoms flow

Atoms is an experimental view in Code Review and Diff Review that offers progressive disclosure. The review is split into small atoms: each independent diff change block (with its exact patch rows) and each source declaration found through the IDE's language support. Every atom gets a very brief summary, and every sentence keeps a link to the exact lines it describes. The Decisions API judges which neighbouring atoms are tightly connected, and those are summarized together so the summaries do not fragment. For diffs, each joined diff unit receives a plain-text summary directly without asking the model for IDs or line numbers; citations are attached deterministically from the unit's changed rows.

Where [Summaries](summaries.md) condense a review's folders and files, Atoms works at the level of single changes and declarations. The view reuses the [Document](document.md) layout: the summaries form the readable wall, grouped by Topics (or by Grouping in Diff Review), and the context rail keeps the topic and group cards. The side column shows source or diff instead of summary notes. A topic or file shows its whole files or diffs in the IDE's own viewers, while a sentence shows only the snippet it cites. When [Summaries](summaries.md) or topic/group summaries are available, whole-file and topic/group previews can also switch to a **Summary** tab showing only the summary for that file, subtopic, or topic/group, and each file block in the document can switch between **Atoms** and **Summary**; sentence snippets show only source or diff. Like the [Tree view](tree-view.md)'s preview, a source card is as tall as its code up to nearly the view's height, opens nearer the top the taller it is, and grows into free space for long lines or to a width the reader drags it to.

The view can be narrowed to a scope, such as a single file, diff, directory, topic, or group, through the [context picker](context-picker.md). The view can always return to the whole review. Merge plans and summaries are saved per file and reused across scopes and IDE restarts while the source or diff stays the same. Continue fills in missing summaries, and Regenerate refreshes the selected scope. The review's setup tab also offers **Atoms** beside the other pipelines, so the whole review's atoms can be generated in the background when the review starts.

Mark individual sentences, entire blocks, or whole files as viewed. The file's shared viewed status changes when all of its pieces are viewed or all are unviewed, or when the whole file is marked. **Show only unviewed** hides reviewed sentences and any blocks or files with nothing left to review.

Chats can start from any level: a sentence, an atom, a file, a topic or group, a preview card, or the whole page. Each opens in a pane beside the document, pinned to the part it was asked from, and reuses the [Chats](chats.md) loop with the review's read-only tools so the model can read and search further. Conversations are kept per part for the review tab's lifetime; a part whose code or summary changes starts a fresh one.

Use [Manage Stored Data](data-management.md) to clear saved Atoms merge plans and summaries, delete shared reviewed-file marks, or remove recorded API traffic. Partial sentence and block marks last for the review tab's lifetime.

Entry points for further exploration:

- [AtomSummaryWorkflow.kt](../src/main/kotlin/dev/insight/review/atoms/AtomSummaryWorkflow.kt) — merging and summarizing atoms
- [AtomMerger.kt](../src/main/kotlin/dev/insight/review/atoms/AtomMerger.kt) — deciding which neighbouring atoms join
- [AtomsPanel.kt](../src/main/kotlin/dev/insight/review/ui/AtomsPanel.kt) — document layout of the view
- [AtomsCanvasCard.kt](../src/main/kotlin/dev/insight/review/ui/AtomsCanvasCard.kt) — the Atoms page
- [AtomChat.kt](../src/main/kotlin/dev/insight/review/atoms/AtomChat.kt) — what an Atoms chat is about and the context it pins
