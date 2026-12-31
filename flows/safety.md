# Safety flow

In both review hubs, the Safety tile opens a category tab for finding security problems and code that can lose, damage or leak data. Three independent kinds of check read the reviewed files, and their results meet on one page:

- **Findings** lists what all checks reported, to filter, dismiss with a reason, open in the source or diff, and export for a person or an agent. Dismissals belong to the project, so they hold in later reviews.
- **Scanners** runs external command line tools, on a copy of the reviewed text unless a tool needs the whole project. They are configured per user and never by the project, and they run only in a trusted project.
- **LLM scan** sends every row of every file to a model, which may also read related code through read-only tools. Its results are saved and shown again for the same files, model and focus.
- **Checks** asks the reader's yes/no questions about each block of code through the Decisions API. A threshold decides which answers are findings; moving it asks nothing again.

A finding is a lead to check, not a proven defect, and an empty list never means the code is safe. Every page therefore says what was not checked. When the review changes, results of unchanged files stay and the other files count as not checked. A stopped run keeps what it has.

The pages are connected with the other views through the [Context picker](context-picker.md). Findings, scanned files, checked blocks and the source beside them can be picked like any other code of the review. From a pick in another view, readers can open the findings of its files or start an LLM scan of them. A pick narrows Safety to whole files, never to lines, so that a finding next to the picked code is not hidden.

Entry points for further exploration:

- [SafetyModel.kt](../src/main/kotlin/dev/insight/review/safety/SafetyModel.kt) — findings, coverage and problems shared by all checks
- [SafetySession.kt](../src/main/kotlin/dev/insight/review/ui/SafetySession.kt) — what the pages of one review share
- [SafetySessionImpl.kt](../src/main/kotlin/dev/insight/review/ui/SafetySessionImpl.kt) — runs, revisions and restored results
- [SafetyContext.kt](../src/main/kotlin/dev/insight/review/ui/SafetyContext.kt) — Safety items as picked contexts
- [ScannerRunner.kt](../src/main/kotlin/dev/insight/review/safety/scanner/ScannerRunner.kt) — external scanners
- [SafetyScan.kt](../src/main/kotlin/dev/insight/review/safety/llm/SafetyScan.kt) — the LLM scan and its coverage
- [SafetyChecks.kt](../src/main/kotlin/dev/insight/review/safety/checks/SafetyChecks.kt) — yes/no questions
