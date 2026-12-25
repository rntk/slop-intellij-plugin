# Report viewer flow

Report viewer lets readers explore Markdown, plain-text, and log reports, including files and pasted text. It opens from the Tools section of the Code Review or Diff Review hub, since it does not depend on a tab's scope, and shows on the selected tab's canvas. References to project files, lines, and code symbols connect reports to source and other review views.

Readers can inspect or discuss selected excerpts and use linked context to continue exploring the project.

Entry points for further exploration:

- [ReportLinkParser.kt](../src/main/kotlin/dev/insight/linkedtext/ReportLinkParser.kt) — resolving project references
- [links](../src/main/kotlin/dev/insight/links/) — shared symbol detection and lookup
- [ReportViewerCanvasCard.kt](../src/main/kotlin/dev/insight/review/ui/ReportViewerCanvasCard.kt) — viewer and review integration
