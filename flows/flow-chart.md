# Flow chart flow

The flow chart reads a function as a sequence of steps. Readers start from a symbol or from a diff, then expand any step to see what it calls or who calls it, so the chart grows in both directions on one canvas. In a diff, changed functions lead and unchanged code is shown as context.

Steps can carry short model-written summaries, and each step links back to its source. Call relationships are based on code analysis and may not describe every runtime path.

Entry points for further exploration:

- [FlowChartCanvas.kt](../src/main/kotlin/dev/insight/callgraph/FlowChartCanvas.kt) — chart rendering and interaction
- [FlowChart.kt](../src/main/kotlin/dev/insight/graph/FlowChart.kt) — chart model
- [enrichment](../src/main/kotlin/dev/insight/enrichment/) — step facts, cards, and summaries
- [DiffFlowChartEditorProvider.kt](../src/main/kotlin/dev/insight/diff/DiffFlowChartEditorProvider.kt) — diff variant
