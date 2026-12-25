# API logs flow

API logs capture raw HTTP request and response traffic for debugging interactions with external LLM and Decisions services. Sensitive authentication headers are excluded, and exchanges persist across IDE restarts. Recording can be toggled directly from the API logs card on the review hub or in Insight settings.

A page opened from the Tools section of the review hub presents this traffic in separate views for each service, allowing developers to inspect payloads, monitor request status, and diagnose integration issues.

Entry points for further exploration:

- [ApiTrafficLog.kt](../src/main/kotlin/dev/insight/core/ApiTrafficLog.kt) — request logging and persistence
- [ApiLogPanel.kt](../src/main/kotlin/dev/insight/apilog/ApiLogPanel.kt) — log inspection panel
- [ApiLogs.kt](../src/main/kotlin/dev/insight/apilog/ApiLogs.kt) — the IDE-wide traffic logs and their file names
