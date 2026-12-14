# Summaries views flow

The Summaries tab lets readers read the [summaries](summaries.md) of a review in several presentations, from an outline to a claim tree that unfolds source or diff viewers at files. Readers can search, hover a claim to see the words and evidence behind it, and mark entries as viewed.

The Outline is a one-pager to skim: the scope summary leads, top-level folders read as separate cards, and repeated or secondary prose is folded away until asked for. The Explorer walks the file hierarchy one page at a time: each page leads with its own summary, then the folders to step into and the files to open.

Code Review and Diff Review share these views. Reading, search, and trace state survives when a view is rebuilt or the presentation changes.

Entry points for further exploration:

- [SummariesCanvasCards.kt](../src/main/kotlin/dev/insight/review/ui/SummariesCanvasCards.kt) — summaries and search cards
- [ChangeSummaryTreePanel.kt](../src/main/kotlin/dev/insight/review/ui/ChangeSummaryTreePanel.kt) — claim tree presentation
- [SummaryTraceSession.kt](../src/main/kotlin/dev/insight/review/ui/SummaryTraceSession.kt) — trace and hover state
