# Context picker flow

The context picker connects code and review views to related actions. Readers choose a scope around a selection, location, or set of files, preview it, and carry it into another view, a summary, a conversation, or a Git action.

The available scopes and actions depend on where the picker was opened, letting hosts contribute both whole-review navigation and subset-scoped views.

Entry points for further exploration:

- [context](../src/main/kotlin/dev/insight/context/) — scopes, picker, and action registry
- [context/actions](../src/main/kotlin/dev/insight/context/actions/) — built-in actions
