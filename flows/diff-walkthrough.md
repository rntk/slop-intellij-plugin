# Diff walkthrough flow

The Walkthrough is a Diff Review view that tells a change as a sequence of steps. Each step links a root diff hunk to the hunks it causes or relates to, pairing a step introduction with per-hunk notes and link reasons while keeping every hunk in the diff visible and accounted for.

Walkthroughs can be generated for the whole diff or scoped to a selected part via the [context picker](context-picker.md). The view presents steps and hunk cards on a [canvas](canvas-session.md), supports card-level and canvas-wide [chats](chats.md), and links back to the [Diffs wall](diffs-wall.md) and IDE editors.

Entry points for further exploration:

- [WalkModel.kt](../src/main/kotlin/dev/insight/diff/walk/WalkModel.kt) — hunks, links, steps, and coverage statuses
- [WalkthroughWorkflow.kt](../src/main/kotlin/dev/insight/diff/walk/WalkthroughWorkflow.kt) — walkthrough generation and verification
- [WalkthroughPage.kt](../src/main/kotlin/dev/insight/diff/walk/ui/WalkthroughPage.kt) — the page and its wiring into the review
