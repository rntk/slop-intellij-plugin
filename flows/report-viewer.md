# Report viewer flow

Report viewer lets readers explore Markdown, plain-text, and log reports within Code Review or Diff Review, including files and pasted text. References to project files, lines, and code symbols connect reports to source and other review views.

Readers can inspect or discuss selected excerpts and use linked context to continue exploring the project.

Entry points for further exploration:

- [ReportLinkParser.kt](../src/main/kotlin/dev/insight/review/ReportLinkParser.kt) — resolving project references
- [links](../src/main/kotlin/dev/insight/links/) — shared symbol detection and lookup
- [ReportViewerCanvasCard.kt](../src/main/kotlin/dev/insight/review/ui/ReportViewerCanvasCard.kt) — viewer and review integration
