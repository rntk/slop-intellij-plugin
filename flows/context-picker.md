# Context picker flow

The context picker connects code and review views to related actions. Readers choose a scope around a selection or location, preview it, and carry it into another view, a summary, or a conversation. The available scopes and actions depend on where the picker was opened.

The picker can also resolve links in selected text, making it possible to explore referenced project files together.

Entry points for further exploration:

- [context](../src/main/kotlin/dev/insight/context/) — scopes, picker, and action registry
- [context/actions](../src/main/kotlin/dev/insight/context/actions/) — built-in actions
