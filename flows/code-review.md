# Code review flow

Code Review is a read-only workspace for exploring a selected codebase scope. It brings together summaries, topics, charts, [Metrics](metrics.md), source views, and conversations so readers can navigate between an overview and the underlying code.

Readers choose the scope as a folder, the project, or an entry file with its dependencies, and can exclude paths with gitignore-like patterns. Review views can also be scoped to a subset of files via the [Context Picker](context-picker.md), and review results can be revisited as the project evolves.

Entry points for further exploration:

- [CodeReviewPanel.kt](../src/main/kotlin/dev/insight/codereview/CodeReviewPanel.kt) — review workspace
- [CodeReviewTab.kt](../src/main/kotlin/dev/insight/codereview/CodeReviewTab.kt) — per-scope review experience
- [CodeScopeControls.kt](../src/main/kotlin/dev/insight/codereview/CodeScopeControls.kt) — scope and exclusions
- [review-shell.md](review-shell.md) — Start page, hub, and tabs
- [charts-tab.md](charts-tab.md) — overview charts and tree exploration
