# Document view flow

Document is a reading view shared by Code Review and Diff Review. It is used by the Summaries, Topics, and Grouping tabs and by the File view. Readers follow source files or diffs as a continuous document, with summaries and the surrounding folder, topic, or change-group context beside the evidence.

As in [Deep topics](deep-topics.md), the document is laid out once and shown through a camera. Zooming, panning, and focusing a file or rail card only move the camera, and Back returns to the previous view. The context rail and margin notes keep a readable size in an overview, and files are always shown whole.

Readers can navigate between context and files, filter reviewed content, and continue into chats, walls, or IDE source and diff views. Document and [Hierarchy](hierarchy.md) present the same review evidence from different perspectives.

Entry points for further exploration:

- [DocumentColumnsPanel.kt](../src/main/kotlin/dev/insight/review/ui/DocumentColumnsPanel.kt): shared document layout, painting, and interaction
- [CameraCanvas.kt](../src/main/kotlin/dev/insight/review/ui/CameraCanvas.kt): camera navigation shared with Deep topics
- [ChangeSummaryHierarchyView.kt](../src/main/kotlin/dev/insight/review/ui/ChangeSummaryHierarchyView.kt): document view of the summary tree
