# Call graph flow

The call graph shows how functions and other code elements call one another. It helps trace a symbol’s callers, callees, and nearby dependencies in the project.

Readers can also open a symbol's source side by side with its callers and callees.

Call relationships are based on code analysis and may not describe every runtime path.

Entry points for further exploration:

- [CallGraphService.kt](../src/main/kotlin/dev/insight/callgraph/CallGraphService.kt) — call graph analysis
- [CallGraphEditor.kt](../src/main/kotlin/dev/insight/callgraph/CallGraphEditor.kt) — graph UI
- [SourceCallChainEditor.kt](../src/main/kotlin/dev/insight/callgraph/SourceCallChainEditor.kt) — side-by-side source chain
- [SourceColumns.kt](../src/main/kotlin/dev/insight/ui/SourceColumns.kt) — column strip and lazily loaded viewers shared by the side-by-side editors
