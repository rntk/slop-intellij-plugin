# Context picker flow

The context picker connects code and review views to related actions. Readers choose a scope around a selection, location, or set of files, preview it, and carry it into another view, a summary, a conversation, or a Git action.

The available scopes and actions depend on where the picker was opened, letting hosts contribute both whole-review navigation and subset-scoped views.

Every view should offer the picker on whatever it shows that maps to code: files, folders, diffs, hunks, symbols, summaries, topics, chart items, and links or selections in prose. A view adds **Context…** to that item's context menu and makes it reachable from the keyboard: the menu key opens the item's menu, and the picker's shortcut opens the picker for the focused item. In the IDE, the picker also works on several selected files and folders, on changes selected in VCS views, and on symbols in hierarchy and usage views.

When several kinds of context are available, the picker groups them under **At cursor**, **Changes**, **Files and folders**, and **Summaries**. It omits empty sections and hides the heading when only one section remains. The host still chooses the initial context, and actions receive the original candidate order.

The Copy actions turn the picked context into text for a chat or code agent. They can copy it as Markdown with its full content (not the cut preview), copy it together with the summaries the picker found for it, copy only its `path:lines` references, or save it as a Markdown file. Multi-file scopes are exported one file per block.

Use Up and Down to move between contexts and see the selected code, diff, or linked summary; folders and sets of files show their paths instead of their contents. Tab moves between contexts and actions. Typing filters actions, Enter runs the selected action, and Escape closes the picker.

Entry points for further exploration:

- [context](../src/main/kotlin/dev/insight/context/) — scopes, picker, and action registry
- [ContextKeyBindings.kt](../src/main/kotlin/dev/insight/ui/ContextKeyBindings.kt) — keyboard access for views that draw their own items
- [context/actions](../src/main/kotlin/dev/insight/context/actions/) — built-in actions
