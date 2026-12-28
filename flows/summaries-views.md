# Summaries views flow

The Summaries hub tile opens a category tab with tiles for the [summaries](summaries.md) presentations—Split, Outline, Explorer, and Tree (plus Diff in Diff Review)—from an outline to a claim tree that unfolds source or diff viewers at files. Clicking any subview tile opens that presentation in its own editor tab without a View selector in the control panel. Readers can search, hover a claim to see the words and evidence behind it, and mark entries as viewed.

In Split, clicking a file or part summary opens a reader with the summary pinned in a compact header above its diff or source. Clicking a folder summary in Diff Review pins the folder summary above all its file diffs, including files in subfolders. As the diffs scroll, the current file's name and summary stick just below the folder summary. Longer summaries scroll within the reader's top header. Folders without diffs open a summary-only reader.

The Outline is a one-pager to skim: the scope summary leads, top-level folders read as separate cards, and repeated or secondary prose is folded away until asked for. The Explorer walks the file hierarchy one page at a time: each page leads with its own summary, then the folders to step into and the files to open.

The Tree can be read from the keyboard: a frame marks the active part, Tab and the arrow keys move it along the branches, and Enter folds or unfolds it.

The Diff presentation puts a file tree beside the diffs of the selected file or folder. As on the [Diffs wall](diffs-wall.md), each file's header carries its summary above its diff and sticks to the top while a long diff scrolls under it. A selected folder's summary stays in a header above the scrolling diffs, along with the file in view and controls to step between files. Readers can hide the summaries to see only the diffs.

Code Review and Diff Review share these views. Reading, search, and trace state survives when a view is rebuilt or the presentation changes.

Entry points for further exploration:

- [SummariesCanvasCards.kt](../src/main/kotlin/dev/insight/review/ui/SummariesCanvasCards.kt) — summaries and search cards
- [ChangeSummaryTreePanel.kt](../src/main/kotlin/dev/insight/review/ui/ChangeSummaryTreePanel.kt) — claim tree presentation
- [ChangeSummaryDiffPanel.kt](../src/main/kotlin/dev/insight/diff/ChangeSummaryDiffPanel.kt) — diff presentation with file and folder summaries
- [SummaryTraceSession.kt](../src/main/kotlin/dev/insight/review/ui/SummaryTraceSession.kt) — trace and hover state
