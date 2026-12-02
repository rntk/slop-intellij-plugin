# Errors handling

The Errors handling flow surfaces error-related constructs found in the files of a code review or diff review. A review tab supplies the current analysis result to a page where a newcomer can browse occurrences and inspect their source context.

When there are many occurrences, the page's Ask tab narrows them: the user asks a yes/no question, each occurrence is judged against it by the Decisions API, and a threshold filters the list. Answers are cached per question, so moving the threshold or revisiting a question needs no new requests.

The page's header also includes a gitignore-style Ignore list (and right-click shortcuts in the tree) to hide matching test files, folders, or modules from the tree and skip them when ranking with the Decisions API.

The page is the best starting point for understanding how results are presented and explored. The analyzer and shared model describe how findings are produced and represented; the review tab connects analysis to the page.

- [Errors handling page](../src/main/kotlin/dev/insight/review/ui/ErrorHandlingPage.kt)
- [Analyzer](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingAnalyzer.kt)
- [Finding model](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingModel.kt)
- [Question ranking](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingRanking.kt)
- [Review tab integration](../src/main/kotlin/dev/insight/review/ui/ReviewTab.kt)

