# Context picker flow

The context picker connects code and review views to related actions. Readers choose a scope around a selection, location, or set of files, preview it, and carry it into another view, a summary, a conversation, or a Git action.

The available scopes and actions depend on where the picker was opened, letting hosts contribute both whole-review navigation and subset-scoped views.

When several kinds of context are available, the picker groups them under **At cursor**, **Changes**, **Files and folders**, and **Summaries**. It omits empty sections and hides the heading when only one section remains. The host still chooses the initial context, and actions receive the original candidate order.

Use Up and Down to move between contexts and see the selected code, diff, or linked summary. Tab moves between contexts and actions. Typing filters actions, Enter runs the selected action, and Escape closes the picker.

Entry points for further exploration:

- [context](../src/main/kotlin/dev/insight/context/) — scopes, picker, and action registry
- [context/actions](../src/main/kotlin/dev/insight/context/actions/) — built-in actions
