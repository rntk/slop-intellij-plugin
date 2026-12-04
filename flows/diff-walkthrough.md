# Diff walkthrough flow

The Walkthrough is a Diff Review view that tells a change as a sequence of steps. Each step is a chain of diff hunks: a root change, what caused it, and what it leads to, such as a renamed function, its call sites, and the tests that cover it. Links between hunks carry a relation (causes, same edit, tests, documents, related) and a short reason.

A step's story is split so it can be read card by card: a short introduction for the whole step, a note for each analyzed hunk saying what that hunk does in it, and each link's reason. Mechanical siblings may go without a note.

Every change is shown. Before a run, the page lists every hunk as pending so the diff can still be browsed. A run never hides a hunk: mechanical siblings, such as the many sites of one rename, may be covered by a single step without being analyzed one by one, and anything the assistant did not reach or link ends up explicitly in a final "Not linked by the assistant" step. The coverage bar counts hunks by status, so it is always clear how much was linked, covered, standalone, or left unlinked.

A run first triages hunks cheaply with the Decisions API (falling back to heuristics) to start from likely roots, then works through seed hunks in independent, bounded turns that record steps and links with dedicated tools. A turn can delegate focused questions to a subagent with read-only tools. Afterwards, decisions verify each link and store a confidence; weak links are kept but drawn as such. Limits and failures are reported as warnings, and a stopped run keeps what it reached.

On the Diff setup tab, select **Walkthrough** and click **Start review and generate** to queue it for the selected files. It runs after the other selected pipelines and skips a walkthrough already completed for the current diff revision.

A walkthrough can also be scoped to one part of the diff. Pick a line, selection, symbol, hunk or file diff in any diff view of the review, open the [context picker](context-picker.md), and choose **Walkthrough of this part**. The run starts from the hunks the pick touches and follows what caused them and what they lead to, a couple of links away, with tighter limits. It lists only what the pick reaches, so leftover hunks elsewhere in the diff are left out instead of being shown as not linked. When a complete walkthrough of the whole change exists, the pick is first cut from it without asking the model, and can be rebuilt on its own. Scoped walkthroughs are kept for the current diff revision, and a selector on the page switches between them and the whole change.

Scheduled runs and runs started from the Walkthrough page or chat appear in IntelliJ's background tasks. The progress bar tracks how many hunks the assistant has handled during seed turns and shows activity during triage and link verification. Cancelling the IDE task stops the same run as the page's Stop button.

The page streams the run's updates in place. Its canvas follows the [canvas session](canvas-session.md) conventions: unbounded pan and zoom, diff cards with their link groups as chips that open linked cards beside them, a step chip on each card that leads back to the step showing it (its root and note open on the left, joined by an arrow), arrows labelled with the relation and the link's reason, a trail from the step's root, and gliding moves. A card's caption above its diff shows the hunk's note in the step it was opened for, or else why the card it was opened from links to it. The step panel lists the notes under the introduction.

Each hunk card can also show its file's summary above its diff via the **summary** chip in the card's title bar (or pressing `S` on the focused card), and the **Summaries** toolbar toggle opens or hides all available summaries across open cards. A file without a summary has one written on request through the ordinary summaries pipeline, saved into the review's Summaries tree so other views reuse it, and card summaries render clickable file, line, and symbol links just as step notes do.

With the canvas focused, the arrow keys pan it. Page Up and Page Down move by a screenful with a small overlap. Hold Shift to page horizontally. Home and End move to the top and bottom of the opened cards.

Each hunk card has its own chats, and the canvas has one about all its cards; one shows at a time beside the canvas. A card's chat knows the hunk, its steps and the hunks linked to it; the canvas chat knows the steps and every card on the canvas with the links between them. Both follow the shared [chats](chats.md) conventions and read the rest of the walkthrough, both sides of the changed files and project files through read-only tools. Links in chat messages keep the reader on the canvas, as on the [Diffs wall](diffs-wall.md): a file, line or symbol link reveals the hunk card that shows it, opening it when it is not on the canvas yet, and opens the editor when no hunk shows it; Ctrl/Cmd+click always opens the editor.

Right-click a hunk card to open the [context picker](context-picker.md). Clicking a diff row uses that row's side and line. The picker can open the current project file in a [canvas session](canvas-session.md) when the file exists locally.

Entry points for further exploration:

- [WalkModel.kt](../src/main/kotlin/dev/insight/diff/walk/WalkModel.kt) — hunks, links, steps, statuses, and the coverage guarantee
- [WalkthroughWorkflow.kt](../src/main/kotlin/dev/insight/diff/walk/WalkthroughWorkflow.kt) — triage, seed turns, limits, and link verification
- [WalkScope.kt](../src/main/kotlin/dev/insight/diff/walk/WalkScope.kt) — what a scoped walkthrough starts from and keeps
- [WalkTools.kt](../src/main/kotlin/dev/insight/diff/walk/WalkTools.kt) — the tools the model reads and records with
- [WalkChat.kt](../src/main/kotlin/dev/insight/diff/walk/WalkChat.kt) — what the chats know and the tools they read with
- [WalkBoard.kt](../src/main/kotlin/dev/insight/diff/walk/ui/WalkBoard.kt) — where opened cards go on the canvas
- [WalkthroughPage.kt](../src/main/kotlin/dev/insight/diff/walk/ui/WalkthroughPage.kt) — the page and its wiring into the review
