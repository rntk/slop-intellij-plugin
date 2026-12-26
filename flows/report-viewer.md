# Report viewer flow

Report viewer lets readers explore Markdown, plain-text, and log reports, from project files, files elsewhere on disk, or pasted text. It opens from the Tools section of the Start page or either review hub, or from the [Context Picker](context-picker.md). It does not depend on the review's source, but opens on the [review canvas](review-shell.md) so its links can reach the review's files.

References to project files, folders, lines, and code symbols become links that connect a report to source and other review views. Readers can discuss, copy, or delete selected excerpts, and carry links and selections into further exploration through the Context Picker. Deleting an excerpt edits the report's file; for pasted text it changes only what is shown.

Entry points for further exploration:

- [ReportViewerCanvasCard.kt](../src/main/kotlin/dev/insight/review/ui/ReportViewerCanvasCard.kt) — viewer and review integration
- [ReportReader.kt](../src/main/kotlin/dev/insight/review/ui/ReportReader.kt) — reading, selections, and excerpt actions
- [ReportLinkParser.kt](../src/main/kotlin/dev/insight/linkedtext/ReportLinkParser.kt) — resolving project references, shared with other views' linked text
- [links](../src/main/kotlin/dev/insight/links/) — shared symbol detection and lookup
