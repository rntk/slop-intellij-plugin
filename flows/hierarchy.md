# Hierarchy view flow

Hierarchy is a structural reading view shared by Code Review and Diff Review. Readers explore folders, topics, or change groups from broad branches on the left to files and their summaries on the right. Expanding a branch reveals its contents; folding it brings its own summary into focus.

**Unfold All** in a branch card's context menu opens the branch and every branch beneath it. Filters and **Show more** still control which cards are displayed.

Readers can adjust the visible depth, filter to **Show only unviewed** entries, trace summary claims back to supporting evidence, preview the files beneath an entry, and continue into focused chats or source and diff views. Hierarchy and [Document](document.md) present the same review evidence from different reading perspectives.

Tab reaches cards and their controls. A frame shows the focused card. Up and Down move within a column, and Left and Right fold or unfold branches or move between parents and children. Enter folds or unfolds a branch or opens a file. Focus follows the card through rebuilds and returns to a visible ancestor if the card disappears.

Entry points for further exploration:

- [HierarchyColumnsPanel.kt](../src/main/kotlin/dev/insight/review/ui/HierarchyColumnsPanel.kt) — shared hierarchy presentation
- [ChangeSummaryHierarchyView.kt](../src/main/kotlin/dev/insight/review/ui/ChangeSummaryHierarchyView.kt) — folder and file summary hierarchy
- [ChangeTopicHierarchyPanel.kt](../src/main/kotlin/dev/insight/review/ui/ChangeTopicHierarchyPanel.kt) — topic and change-group hierarchy
