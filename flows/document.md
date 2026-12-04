# Document view flow

Document is a reading view shared by Code Review and Diff Review. Readers follow source files or diffs as a continuous document, with summaries and surrounding folder, topic, or change-group context alongside the evidence.

Readers can navigate between context and files, filter reviewed content, and continue into chats, walls, or IDE source and diff views. Document and [Hierarchy](hierarchy.md) present the same review evidence from different perspectives.

Entry points for further exploration:

- [ChangeTopicsView.kt](../src/main/kotlin/dev/insight/review/ui/ChangeTopicsView.kt) — shared document layout
- [ChangeSummaryHierarchyView.kt](../src/main/kotlin/dev/insight/review/ui/ChangeSummaryHierarchyView.kt) — document view of the summary tree
