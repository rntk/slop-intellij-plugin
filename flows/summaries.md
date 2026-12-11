# Summaries flow

Summaries provide a hierarchical guide to a review scope, from an overall view down to files and sections. Claims link to supporting summaries or source and diff evidence so readers can trace them back to their context.

Code Review and Diff Review share summaries across views, including [Hierarchy](hierarchy.md), [Document](document.md), and the [Summaries tab views](summaries-views.md). Readers can generate missing summaries, regenerate entries, and track reviewed status.

Generation is an internal background pipeline, separate from the review chat: it starts from the views or the Start page, reports progress in the IDE, and the chat only answers questions.

Entry points for further exploration:

- [ReviewSummaryModel.kt](../src/main/kotlin/dev/insight/review/ReviewSummaryModel.kt) — summary structure and citations
- [ReviewSummarizer.kt](../src/main/kotlin/dev/insight/review/ReviewSummarizer.kt) — summary generation and persistence
- [ChangeSummarizer.kt](../src/main/kotlin/dev/insight/diff/ChangeSummarizer.kt) — diff review summaries
