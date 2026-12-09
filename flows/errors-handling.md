# Constructs flow

The Constructs view helps readers explore syntax constructs found in a code or diff review: error handling, control flow, resources, concurrency, and comments. Readers choose which categories and kinds to focus on (error handling by default), then narrow the list with path ignore rules and a fuzzy search over chosen fields (construct, code, source, path), group into topics, inspect in context, export, or discuss occurrences in a focused chat. Questions to the LLM — a yes/no score (Ask) or a written answer (Chats) — can cover every occurrence left after filtering at once or just one picked occurrence. Language support detects the kinds it can; other kinds stay empty.

Entry points for further exploration:

- [ErrorHandlingPage.kt](../src/main/kotlin/dev/insight/review/ui/ErrorHandlingPage.kt) — browsing, kind selection, and review actions
- [ErrorHandlingModel.kt](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingModel.kt) — construct categories, kinds, and filtering
- [ErrorHandlingAnalyzer.kt](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingAnalyzer.kt) — finding occurrences
- [ErrorHandlingTopics.kt](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingTopics.kt) — grouping occurrences
- [ErrorChatsTab.kt](../src/main/kotlin/dev/insight/review/ui/ErrorChatsTab.kt) — per-occurrence LLM answers and follow-up threads
- [ErrorHandlingBatchChat.kt](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingBatchChat.kt) — running per-occurrence LLM prompts and caching answers
