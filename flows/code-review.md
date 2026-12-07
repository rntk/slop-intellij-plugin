# Code review flow

Code Review is a read-only workspace for exploring a selected codebase scope. It brings together summaries, topics, charts, source views, and conversations so readers can navigate between an overview and the underlying code.

The workspace supports focused exploration of declarations and relationships, as well as questions grounded in the selected scope. Review results can be revisited as the project evolves.

Entry points for further exploration:

- [Charts tab flow](charts-tab.md), [Deep topics flow](deep-topics.md), and [Document flow](document.md) — ways to explore a scope
- [CodeReviewPanel.kt](../src/main/kotlin/dev/insight/codereview/CodeReviewPanel.kt) — review workspace
- [CodeReviewTab.kt](../src/main/kotlin/dev/insight/codereview/CodeReviewTab.kt) — per-scope review experience
