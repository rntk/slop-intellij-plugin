# Deep topics flow

Deep topics groups code by what it does, giving readers a way to explore a review scope or a focused part of a project by topic. It works at the level of declarations where possible and connects the resulting topics back to source code.

The flow classifies code units with supporting context and presents the results for exploration. Topics can then be summarized bottom up, as in the Code Review Topics view: each code unit is described first, reusing what classification already said about it, and every topic and subtopic is condensed from the summaries beneath it up to an overview of the whole scope. Saved topics and summaries can be reused as the code and scope change.

In Code Review and Diff Review, the Deep topics tile opens a category with Hierarchy, Tree, Radar, and Document. Each opens in its own editor tab and shares the same classification and summaries.

The Document view lays the source out once and shows it through a camera, as the Code heatmap does: zooming and focusing only move the camera, while the topic rail and margin notes keep a readable size in an overview.

Entry points for further exploration:

- [DeepTopics.kt](../src/main/kotlin/dev/insight/codereview/DeepTopics.kt) — source units and topic generation
- [DeepTopicsView.kt](../src/main/kotlin/dev/insight/codereview/DeepTopicsView.kt) — presentation and orchestration
- [DeepTopicsDocumentPanel.kt](../src/main/kotlin/dev/insight/review/ui/DeepTopicsDocumentPanel.kt) — the Document view
- [DeepTopicsIndex.kt](../src/main/kotlin/dev/insight/codereview/DeepTopicsIndex.kt) — saved topic results
- [DeepTopicSummaries.kt](../src/main/kotlin/dev/insight/codereview/DeepTopicSummaries.kt) — topic summaries
