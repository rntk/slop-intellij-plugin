# Review shell flow

Code Review and Diff Review share one shell around their views, reached from a single tool window icon. Its [Start page](diff-scope.md) lists the sources of both reviews, and the picked source decides which review starts; its files and the analyses to generate show beside the list. Starting opens that review's hub, which shows the review's scope and tiles that open its views or second-level category tabs of subview tiles (such as [Summaries](summaries-views.md), **File tree**, [Charts](charts-tab.md), [Topics](topics-tab.md), [Heatmap](code-heatmap.md), and Diff Review's [Words](diff-words.md)).

Each panel holds a single review of the chosen source. Narrower questions are answered inside it rather than by separate reviews: views take their own sub-scope (a wall, an Atoms scope, a picked file), To Chat focuses the review's chat on a file or summary, and reviewed marks track progress. Reviews opened from elsewhere, such as a folder's Topics or a file's summary, move the review to that source.

In both review hubs, the **File tree** tile opens a category tab of file-structure-first views — [Hierarchy](hierarchy.md), [Tree](tree-view.md), and [Document](document.md). Each opens its own editor tab.

In Diff Review, the Grouping hub tile opens a category tab with Hierarchy, Tree, Radar, and Document tiles. Each opens its own editor tab and uses the same grouping results.

In both review hubs, the [Deep topics](deep-topics.md) tile opens a category tab with Hierarchy, Tree, Radar, and Document tiles. Each opens its own editor tab and uses the same deep topic results.

Every view is ready for the keyboard as soon as it opens: focus starts on its logical first item, such as a card, a node, or a tree. When a view rebuilds, focus stays on the same item or returns to the first one, and never leaves the tab, so IDE shortcuts such as closing the tab keep working. A new view declares its first item and rebuilds its content through the shared focus helpers. Updates never take focus from another part of the IDE.

The [Hierarchy](hierarchy.md) views for files, topics, and groups share keyboard navigation and a visible focus frame.

In Code Review, the Words hub tile opens a category tab with Words and Constructs tiles. Each opens its own editor tab and shares the same file or folder scope.

In both review hubs, the [Metrics](metrics.md) tile opens a category tab with Metrics, Complexity, and Trend tiles. Each opens its own editor tab.

In both review hubs, the [Safety](safety.md) tile opens a category tab with Findings, Scanners, LLM scan, and Checks tiles. Each opens its own editor tab.

In Diff Review, the [Moves](diff-moves.md) hub tile opens a category tab with Chart and Document tiles. Each opens its own editor tab.

In both review hubs, the [Heatmap](code-heatmap.md) tile opens a category tab with Heatmap and [Code match](code-match.md) subview tiles, each opening in its own editor tab.

The review's state follows its source snapshot by revision: results of unchanged files are kept and saved per source, and the views read the same state. A scope has no file-count or total-size cap. Code Review keeps file metadata in memory and stores compressed captured text in temporary files. Code Review opens its hub on the scope's listing and reads the files only when a view, the chat, or a requested analysis needs them. Files whose disk modification time, size, and type match an earlier load supply metadata from the index. Their text is read on demand and must match the indexed fingerprint. If the text changed or became unavailable, using that file's evidence requires reloading the review. Analyses such as summaries, topics, and walkthroughs run as background pipelines started from the views, not as chat commands. Views are hosted on a shared canvas that also holds notes and single-file views; the chats of both reviews live in the side tool window. The Code heatmap is the exception: its subview tile opens an editor tab of its own, scoped to the review's files, which for a diff are only the changed files.

The Start page and each hub have a Tools section that opens pages that do not depend on the review's source: the [Report viewer](report-viewer.md), saved [Canvas sessions](canvas-session.md), and [API logs](api-logs.md). The Report viewer opens on the review canvas so its links can reach the review's files.

Entry points for further exploration:

- [ReviewLauncher.kt](../src/main/kotlin/dev/insight/review/ui/ReviewLauncher.kt) — Start page with the sources of both reviews and the Tools section
- [ReviewStartScreen.kt](../src/main/kotlin/dev/insight/review/ui/ReviewStartScreen.kt) — one review's files and analyses on the Start page
- [ReviewHubScreen.kt](../src/main/kotlin/dev/insight/review/ui/ReviewHubScreen.kt) — hub and view tiles
- [ReviewCategoryScreen.kt](../src/main/kotlin/dev/insight/review/ui/ReviewCategoryScreen.kt) — second-level category tab with subview tiles
- [ReviewHost.kt](../src/main/kotlin/dev/insight/review/ui/ReviewHost.kt) — navigation between hub, Start page, and chat
- [ReviewWorkspace.kt](../src/main/kotlin/dev/insight/review/ui/ReviewWorkspace.kt) — the review's chat, canvas, and views
- [ReviewState.kt](../src/main/kotlin/dev/insight/review/ReviewState.kt) — review state, revisions, and persistence
- [TopicLayer.kt](../src/main/kotlin/dev/insight/review/TopicLayer.kt) — a topic assignment with its summaries, used once for Topics and once for Grouping
- [CanvasPages.kt](../src/main/kotlin/dev/insight/review/CanvasPages.kt) — which view pages and Wall scope are on the canvas
- [ReviewPipelines.kt](../src/main/kotlin/dev/insight/review/ReviewPipelines.kt) — background analysis pipelines
- [FocusTargets.kt](../src/main/kotlin/dev/insight/ui/FocusTargets.kt) — where focus starts and how rebuilds keep it
