# Diff review flow

Diff Review is a read-only workspace for understanding a selected code comparison. It brings together summaries, topics, deep topics, change groups, charts, diff views, and conversations so reviewers can move between an overview and the underlying changes.

The [Walkthrough](diff-walkthrough.md) connects related changes into a navigable explanation. Other views help reviewers explore the comparison by file, vocabulary, or relationship to surrounding code.

Entry points for further exploration:

- [Charts tab flow](charts-tab.md), [Diffs wall flow](diffs-wall.md), and [Document flow](document.md) — ways to explore a comparison
- [DiffReviewPanel.kt](../src/main/kotlin/dev/insight/diff/DiffReviewPanel.kt) — review workspace
- [DiffReviewWorkspace.kt](../src/main/kotlin/dev/insight/diff/DiffReviewWorkspace.kt) — the diff review session
