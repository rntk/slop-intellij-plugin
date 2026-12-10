# Context picker flow

The context picker connects code and review views to related actions. Readers choose a scope around a selection or location, preview it, and carry it into another view, a summary, or a conversation. The available scopes and actions depend on where the picker was opened.

When the picker is opened inside a review, it can open that review's views. Most open the whole review; [Atoms](atoms.md) can also open only the picked file, diff, directory, topic, or group.

For any project file, directory, or multi-file non-patch scope (such as a [Canvas session](canvas-session.md) walk, the whole canvas graph, or linked files), the picker can open Topics, [Deep Topics](deep-topics.md), [Atoms](atoms.md), or [Constructs](errors-handling.md) scoped directly to those files.

The picker can also resolve links in selected text, making it possible to explore referenced project files together.

When Git is available, whole-file scopes can be staged or committed from the picker. A multi-file scope, such as a topic or group, acts on all of its files at once.

Entry points for further exploration:

- [context](../src/main/kotlin/dev/insight/context/) — scopes, picker, and action registry
- [context/actions](../src/main/kotlin/dev/insight/context/actions/) — built-in actions
