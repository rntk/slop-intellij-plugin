# Call graph flow

The call graph shows how functions and other code elements call one another. It helps trace a symbol’s callers, callees, and nearby dependencies in the project.

Readers can also open a symbol's source side by side with its callers and callees, or read it as a [flow chart](flow-chart.md).

Call relationships are based on code analysis and may not describe every runtime path.

Entry points for further exploration:

- [CallGraphService.kt](../src/main/kotlin/dev/insight/callgraph/CallGraphService.kt) — call graph analysis
- [CallGraphEditor.kt](../src/main/kotlin/dev/insight/callgraph/CallGraphEditor.kt) — graph UI
- [SourceCallChainEditor.kt](../src/main/kotlin/dev/insight/callgraph/SourceCallChainEditor.kt) — side-by-side source chain
