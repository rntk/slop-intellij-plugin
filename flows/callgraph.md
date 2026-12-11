# Call graph flow

The call graph shows how functions and other code elements call one another. It helps trace a symbol’s callers, callees, and nearby dependencies in the project.

Use the **Flow Chart** to explore control flow from selected symbols. Call relationships are based on code analysis and may not describe every runtime path.

Entry points for further exploration:

- [CallGraphService.kt](../src/main/kotlin/dev/insight/callgraph/CallGraphService.kt) — call graph analysis
- [CallGraphEditor.kt](../src/main/kotlin/dev/insight/callgraph/CallGraphEditor.kt) — graph UI
