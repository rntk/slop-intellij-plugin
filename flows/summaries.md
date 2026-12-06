# Summaries flow

Summaries provide a hierarchical guide to a review scope, from an overall view down to files and sections. Claims link to supporting summaries or source and diff evidence so readers can trace them back to their context.

Code Review and Diff Review share summaries across views, including [Hierarchy](hierarchy.md) and [Document](document.md). Readers can generate missing summaries, regenerate entries, and track reviewed status.

Generation splits large folders into groups and large files into parts, so each summary condenses only a few entries. These intermediate summaries feed the summaries above them, but views never show them: readers see only real files, folders, and their final summaries, and citations read through to them.

Entry points for further exploration:

- [ReviewSummaryModel.kt](../src/main/kotlin/dev/insight/review/ReviewSummaryModel.kt) — summary structure and citations
- [ReviewSummarizer.kt](../src/main/kotlin/dev/insight/review/ReviewSummarizer.kt) — shared summary generation
- [ChangeSummarizer.kt](../src/main/kotlin/dev/insight/diff/ChangeSummarizer.kt) — diff review summaries
