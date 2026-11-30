# Errors handling

The Errors handling flow surfaces error-related constructs found in the files of a code review or diff review. A review tab supplies the current analysis result to a page where a newcomer can browse occurrences and inspect their source context.

The page is the best starting point for understanding how results are presented and explored. The analyzer and shared model describe how findings are produced and represented; the review tab connects analysis to the page.

- [Errors handling page](../src/main/kotlin/dev/insight/review/ui/ErrorHandlingPage.kt)
- [Analyzer](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingAnalyzer.kt)
- [Finding model](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingModel.kt)
- [Review tab integration](../src/main/kotlin/dev/insight/review/ui/ReviewTab.kt)

