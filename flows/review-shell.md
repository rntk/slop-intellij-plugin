# Review shell flow

Code Review and Diff Review share one shell around their views. A Start page lets readers choose what to review, browse its files, and pick which analyses to generate. A hub then lists the review's tabs, each with tiles that open its views, such as [Summaries](summaries-views.md), [Charts](charts-tab.md), or [Document](document.md).

Each tab has its own scope and state, and its chat lives in the side tool window. Analyses such as summaries, topics, walkthroughs, and explanations run as background pipelines started from the views, not as chat commands. Views are hosted on a shared canvas that also holds notes and single-file views.

Below the tabs, the hub's Tools section opens pages that do not depend on a tab's scope: the [Report viewer](report-viewer.md), saved [Canvas sessions](canvas-session.md), and [API logs](api-logs.md). The hub is the plugin's one place to reach them, rather than separate tool windows.

Entry points for further exploration:

- [ReviewStartScreen.kt](../src/main/kotlin/dev/insight/review/ui/ReviewStartScreen.kt) — Start page
- [ReviewHubScreen.kt](../src/main/kotlin/dev/insight/review/ui/ReviewHubScreen.kt) — hub, tab tiles, and Tools section
- [WorkbenchToolPages.kt](../src/main/kotlin/dev/insight/review/ui/WorkbenchToolPages.kt) — scope-independent pages opened from the hub
- [ReviewPipelines.kt](../src/main/kotlin/dev/insight/review/ReviewPipelines.kt) — background analysis pipelines
- [ReviewTabsController.kt](../src/main/kotlin/dev/insight/review/ui/ReviewTabsController.kt) — tab lifecycle and navigation
- [ReviewTabState.kt](../src/main/kotlin/dev/insight/review/ReviewTabState.kt) — shared per-tab state
- [NoteCanvas.kt](../src/main/kotlin/dev/insight/review/ui/NoteCanvas.kt) — canvas hosting the views
