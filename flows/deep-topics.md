# Deep topics flow

Deep topics groups code by what it does, giving readers a way to explore a review scope or a focused part of a project by topic. It works at the level of declarations where possible and connects the resulting topics back to source code.

The flow extracts code units, uses a model to classify them with supporting context, and presents the results for exploration. Saved results can be reused as the code and scope change.

Sections with little meaning of their own, such as imports, are not sent to the model. Each import line is labeled by the path it imports; neighbouring imports with similar paths share their common prefix, such as `com.google.gson.*`, while dissimilar ones keep their full names. Their reasons name the topics of the project code they import and are recomputed whenever those topics change rather than saved.

The Document view shows each file whole and unchanged, with topic cards on a side rail aligned to the declarations they classify; hovering a card or a declaration highlights its counterpart. The view zooms and scrolls from the mouse and keyboard; zooming plays on snapshots of the view and keeps the code under the pointer in place, rebuilding the real layout only when needed. Clicking a topic card or a code block zooms to a fixed reading scale at the start of the block, and Back swaps that view with the previous one so readers can jump in and out while exploring.

Entry points for further exploration:

- [DeepTopics.kt](../src/main/kotlin/dev/insight/codereview/DeepTopics.kt) — source units and topic generation
- [DeepTopicsImports.kt](../src/main/kotlin/dev/insight/codereview/DeepTopicsImports.kt) — topics composed for imports without a model
- [DeepTopicsView.kt](../src/main/kotlin/dev/insight/codereview/DeepTopicsView.kt) — presentation and orchestration
- [DeepTopicsDocumentPanel.kt](../src/main/kotlin/dev/insight/review/ui/DeepTopicsDocumentPanel.kt) — Document view of whole files with the aligned topic rail
- [DeepTopicsDocumentNavigation.kt](../src/main/kotlin/dev/insight/review/ui/DeepTopicsDocumentNavigation.kt) — zoom, keyboard navigation, and jumping in and out of topics
- [DeepTopicsIndex.kt](../src/main/kotlin/dev/insight/codereview/DeepTopicsIndex.kt) — saved topic results
