# Code review flow

Code Review is a read-only workspace for exploring a selected codebase scope. It brings together summaries, topics, charts, [Metrics](metrics.md), source views, and conversations so readers can navigate between an overview and the underlying code.

The workspace supports focused exploration of declarations and relationships, current-state code metrics, function complexity, commit-range metric trends, and questions grounded in the selected scope. Review results can be revisited as the project evolves.

Views such as Topics, [Deep Topics](deep-topics.md), [Atoms](atoms.md), and [Constructs](errors-handling.md) can also be opened for a single file, directory, or fixed set of files (such as a [Canvas session](canvas-session.md) walk or graph) via the [Context Picker](context-picker.md), with generation scoped to that subset.

Entry points for further exploration:

- [Charts tab flow](charts-tab.md), [Deep topics flow](deep-topics.md), and [Document flow](document.md) — ways to explore a scope
- [CodeReviewPanel.kt](../src/main/kotlin/dev/insight/codereview/CodeReviewPanel.kt) — review workspace
- [CodeReviewTab.kt](../src/main/kotlin/dev/insight/codereview/CodeReviewTab.kt) — per-scope review experience
