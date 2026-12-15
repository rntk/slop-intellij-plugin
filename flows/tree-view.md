# Tree view flow

The Tree view in the **File tree** category (see [Review shell](review-shell.md)) helps readers explore a review as a hierarchy of directories and files. The canvas connects that structure to summaries, topics or groups, and relationships between files.

Readers can narrow their exploration, preview source or diffs, track viewed status, and follow context into other review views. Available information depends on the review and its data.

Entry points for further exploration:

- [ReviewTreeBoard.kt](../src/main/kotlin/dev/insight/review/ReviewTreeBoard.kt) — tree board model
- [TreeBoardView.kt](../src/main/kotlin/dev/insight/review/ui/TreeBoardView.kt) — tree board view
- [TreeSourcePreview.kt](../src/main/kotlin/dev/insight/review/ui/TreeSourcePreview.kt) — source and diff previews
