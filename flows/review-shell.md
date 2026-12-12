# Review shell flow

Code Review and Diff Review share one shell around their views. A Start page lets readers choose what to review, browse its files, and pick which analyses to generate. A hub then shows the review's scope and tiles that open its views, such as [Summaries](summaries-views.md), [Charts](charts-tab.md), or [Document](document.md).

Each panel holds a single review of the chosen source. Narrower questions are answered inside it rather than by separate reviews: views take their own sub-scope (a wall, an Atoms scope, a picked file), To Chat focuses the review's chat on a file or summary, and reviewed marks track progress. Reviews opened from elsewhere, such as a folder's Topics or a file's summary, move the review to that source.

The review's state follows its source snapshot by revision: results of unchanged files are kept and saved per source, and the views read the same state. Analyses such as summaries, topics, walkthroughs, and explanations run as background pipelines started from the views, not as chat commands. Views are hosted on a shared canvas that also holds notes and single-file views; the chat lives in the side tool window.

Below the tiles, the hub's Tools section opens pages that do not depend on the review's source: the [Report viewer](report-viewer.md), saved [Canvas sessions](canvas-session.md), and [API logs](api-logs.md). The Report viewer opens on the review canvas so its links can reach the review's files.

Entry points for further exploration:

- [ReviewStartScreen.kt](../src/main/kotlin/dev/insight/review/ui/ReviewStartScreen.kt) — Start page
- [ReviewHubScreen.kt](../src/main/kotlin/dev/insight/review/ui/ReviewHubScreen.kt) — hub, view tiles, and Tools section
- [ReviewHost.kt](../src/main/kotlin/dev/insight/review/ui/ReviewHost.kt) — navigation between hub, Start page, and chat
- [ReviewWorkspace.kt](../src/main/kotlin/dev/insight/review/ui/ReviewWorkspace.kt) — the review's chat, canvas, and views
- [ReviewState.kt](../src/main/kotlin/dev/insight/review/ReviewState.kt) — review state, revisions, and persistence
- [ReviewPipelines.kt](../src/main/kotlin/dev/insight/review/ReviewPipelines.kt) — background analysis pipelines
