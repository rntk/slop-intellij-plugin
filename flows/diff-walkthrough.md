# Diff walkthrough flow

The Walkthrough is a Diff Review view that tells a change as a sequence of steps. Each step links a root diff hunk to the hunks it causes or relates to, pairing a step introduction with per-hunk notes and link reasons while keeping every hunk in the diff visible and accounted for.

Walkthroughs can be generated for the whole diff or scoped to a selected part via the [context picker](context-picker.md). The view presents steps and hunk cards on a [canvas](canvas-session.md), supports card-level and canvas-wide [chats](chats.md), shows [file summaries](summaries.md), and links back to the [Diffs wall](diffs-wall.md) and IDE editors.

It reads like the Diffs wall: a card can be focused, scrolled and left again from the keyboard, and Skim lays every change out in one column. Skim follows the steps' order rather than the file order. The step list folds away to give the canvas its room.

Viewed marks are kept per change, so one file can be reviewed across several steps. They stay in step with the file marks the other review views use: a file counts as viewed once all of its changes are. The page can narrow to unviewed or viewed changes.

Entry points for further exploration:

- [WalkModel.kt](../src/main/kotlin/dev/insight/diff/walk/WalkModel.kt) — hunks, links, steps, and coverage statuses
- [WalkthroughWorkflow.kt](../src/main/kotlin/dev/insight/diff/walk/WalkthroughWorkflow.kt) — walkthrough generation and verification
- [WalkViewed.kt](../src/main/kotlin/dev/insight/diff/walk/WalkViewed.kt) — per-change viewed marks and the reading order
- [WalkCanvas.kt](../src/main/kotlin/dev/insight/diff/walk/ui/WalkCanvas.kt) — cards, focused reading, and the skim column
- [WalkthroughPage.kt](../src/main/kotlin/dev/insight/diff/walk/ui/WalkthroughPage.kt) — the page and its wiring into the review
