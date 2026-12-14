# Constructs flow

The Constructs view helps readers explore syntax constructs found in a code or diff review across language-supported categories. One shared filter bar picks the occurrences (construct kinds, ignored paths, changed lines, search, and an optional yes/no question the LLM ranks occurrences by), and every tab and Export work on that same set:

- **Browse** lists the occurrences beside their source, with a docked chat about one occurrence or file.
- **Answers** asks one question about every occurrence and shows each LLM answer, with follow-up threads.
- **Topics** groups the occurrences into LLM-classified topics.

Entry points for further exploration:

- [ErrorHandlingPage.kt](../src/main/kotlin/dev/insight/review/ui/ErrorHandlingPage.kt) — filter bar, rank filter, Browse tab, and Export
- [ErrorHandlingModel.kt](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingModel.kt) — construct categories, kinds, and filtering
- [ErrorHandlingAnalyzer.kt](../src/main/kotlin/dev/insight/review/errors/ErrorHandlingAnalyzer.kt) — finding occurrences
- [ErrorChatsTab.kt](../src/main/kotlin/dev/insight/review/ui/ErrorChatsTab.kt) — per-occurrence LLM answers and follow-up threads
