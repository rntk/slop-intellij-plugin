# Constructs flow

The Constructs view helps readers explore syntax constructs found in a code or diff review across language-supported categories. Readers can filter occurrences by kind, path rules, or search, group them into topics, inspect them in context, export results, or ask LLM questions across filtered occurrences or in focused per-occurrence chats.

Entry points for further exploration:

- [ErrorHandlingPage.kt](../src/main/kotlin/dev/insight/review/ui/ErrorHandlingPage.kt) — browsing, kind selection, and review actions
- [ErrorHandlingModel.kt](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingModel.kt) — construct categories, kinds, and filtering
- [ErrorHandlingAnalyzer.kt](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingAnalyzer.kt) — finding occurrences
- [ErrorChatsTab.kt](../src/main/kotlin/dev/insight/review/ui/ErrorChatsTab.kt) — per-occurrence LLM answers and follow-up threads
