# Deep topics flow

Deep topics groups code by what it does, giving readers a way to explore a review scope or a focused part of a project by topic. It works at the level of declarations where possible and connects the resulting topics back to source code.

The flow extracts code units, uses a model to classify them with supporting context, and presents the results for exploration. Saved results can be reused as the code and scope change.

Entry points for further exploration:

- [DeepTopics.kt](../src/main/kotlin/dev/insight/codereview/DeepTopics.kt) — source units and topic generation
- [DeepTopicsView.kt](../src/main/kotlin/dev/insight/codereview/DeepTopicsView.kt) — presentation and orchestration
- [DeepTopicsIndex.kt](../src/main/kotlin/dev/insight/codereview/DeepTopicsIndex.kt) — saved topic results
