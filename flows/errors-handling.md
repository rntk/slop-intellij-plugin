# Errors handling

The Errors handling flow surfaces error-related constructs found in the files of a code review or diff review. A review tab supplies the current analysis result to a page where a newcomer can browse occurrences and inspect their source context.

When there are many occurrences, the page's Ask tab narrows them: the user asks a yes/no question, each occurrence is judged against it by the Decisions API, and a threshold filters the list. Answers are cached per question, so moving the threshold or revisiting a question needs no new requests.

The page's Topics tab classifies the occurrences in the current filter with the same pipeline and views as the Code Review Topics view, treating each occurrence instead of each file as an entry. The model sees the occurrence with surrounding code and may read and list project files for more context; it returns a hierarchical topic (how the failure is handled, then which failure) and a short reason shown as the occurrence's summary. Topics and sites in the Topics tab offer the [Context picker](context-picker.md) (for example, to open on the [Diffs wall](diffs-wall.md) or Code wall, in a [canvas session](canvas-session.md), or in editors).

The page's header also includes a gitignore-style Ignore list (and right-click shortcuts in the tree) to hide matching test files, folders, or modules from the tree and skip them when ranking with the Decisions API, plus an **Export** menu to copy or save the currently filtered list of files and line ranges as Markdown, `path:line` / `path:start-end` plain text, or JSON (for example, to paste into or pass to a coding agent). Topics and sites in the Topics tab also offer a right-click **Export** submenu scoped to that topic or site.

In **Occurrences**, right-click a file or an occurrence and choose **Context…**. An occurrence opens the picker with its lines selected so you can jump directly to the relevant code. You can also chat with the LLM in the context of either the selected occurrence (**Chat** in the toolbar or **Chat about occurrence** in the tree/Topics context menu) or the whole file (**Chat file** or **Chat about file**). Each chat opens in a dock beside the viewer with the current snippet and file metadata pinned in context, plus read-only project tools (`list_files`, `read_file`, `search_text`) so the model can inspect more of the file or related project files when needed.

The page is the best starting point for understanding how results are presented and explored. The analyzer and shared model describe how findings are produced and represented; the review tab connects analysis to the page.

- [Errors handling page](../src/main/kotlin/dev/insight/review/ui/ErrorHandlingPage.kt)
- [Analyzer](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingAnalyzer.kt)
- [Finding model](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingModel.kt)
- [Question ranking](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingRanking.kt)
- [Occurrence topics](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingTopics.kt)
- [Scoped chat](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingChat.kt)
- [Export formatting](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingExport.kt)
- [Review tab integration](../src/main/kotlin/dev/insight/review/ui/ReviewTab.kt)

