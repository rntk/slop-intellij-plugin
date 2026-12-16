package dev.insight.decisions

enum class DecisionBackend(
    val googleModel: String? = null,
) {
    SYSTEM_ONE,
    GEMINI_DECISION_2("gemini-decision-2"),
    GEMINI_DECISION_1("gemini-decision-1"),
}
