# Topics tab flow

The Topics tab groups the files of a review under topics, or change groups in Diff Review, so readers can see what a review is about before reading file by file. Readers can switch between a document, a hierarchy, a tree, and a radar comparison of topic sizes, and run a new turn to refine the grouping.

Topics link to the same summaries and source previews as the other views. This is separate from [Deep topics](deep-topics.md), which classify code at the declaration level.

Entry points for further exploration:

- [ReviewTopics.kt](../src/main/kotlin/dev/insight/review/ReviewTopics.kt) — topic model
- [TopicsCanvasCard.kt](../src/main/kotlin/dev/insight/review/ui/TopicsCanvasCard.kt) — tab card and state
- [ChangeTopicsView.kt](../src/main/kotlin/dev/insight/review/ui/ChangeTopicsView.kt) — topic presentations
