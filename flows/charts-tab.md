# Charts tab flow

The Charts category offers shared visual ways to explore a Code Review scope or a Diff Review comparison. Readers can navigate the project hierarchy, compare metrics, inspect relationships between files, and open summaries or source context. Code Review also offers views of recognized code declarations.

The Charts hub tile opens a category tab with tiles for **File metrics** (**Changed lines** in Diff Review), **Circles**, and **Radar**. Clicking a subview tile opens that chart in its own editor tab, with no chart selector in the control panel. Open chart tabs (as well as the [Tree view](tree-view.md), which opens from the **File tree** category) share the scope, metric tabs, directory, and search.

Charts connect to the wider review: readers can search for relevant files, explore topics or groups, and carry selected context into other views.

Entry points for further exploration:

- [Code review flow](code-review.md) and [Diff review flow](diff-review.md) — the review workspaces
- [Tree view flow](tree-view.md) — exploring the tree and its connections
- [ChartsCanvasCard.kt](../src/main/kotlin/dev/insight/review/ui/ChartsCanvasCard.kt) — shared Charts page
