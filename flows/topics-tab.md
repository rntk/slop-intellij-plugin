# Topics flow

The Topics tab groups the files of a review under topics, or change groups in Diff Review, so readers can see what a review is about before reading file by file. The Topics hub tile opens a category tab with tiles for **Hierarchy**, **Tree**, **Radar**, and **Document**. Each tile opens its own editor tab. All four use the same topic assignments and summaries, and readers can run a new turn from any of them to refine the grouping.

Topics link to the same summaries and source previews as the other views. This is separate from [Deep topics](deep-topics.md), which classify code at the declaration level.

Entry points for further exploration:

- [ReviewTopics.kt](../src/main/kotlin/dev/insight/review/ReviewTopics.kt) — topic model
- [TopicsCanvasCard.kt](../src/main/kotlin/dev/insight/review/ui/TopicsCanvasCard.kt) — tab card and state
- [ChangeTopicsView.kt](../src/main/kotlin/dev/insight/review/ui/ChangeTopicsView.kt) — topic presentations
