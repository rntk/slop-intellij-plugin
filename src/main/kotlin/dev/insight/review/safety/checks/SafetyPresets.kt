package dev.insight.review.safety.checks

enum class SafetyPresetKind {
    /** The text is one yes/no question per line. */
    CHECKS,

    /** The text is free-form guidance for the LLM scan. */
    LLM_FOCUS,
}

/** A text to paste into an editable field. Nothing else refers to the preset once pasted. */
data class SafetyPreset(
    val id: String,
    val name: String,
    val kind: SafetyPresetKind,
    val text: String,
)

/**
 * The presets that ship with the plugin. Every question can be answered from one block of code, and "yes" always means a
 * possible problem, so that one threshold works for all of them.
 */
object SafetyPresets {
    val BUILT_IN: List<SafetyPreset> =
        listOf(
            checks(
                "injection",
                "Injection",
                "Is text from a user, file or network put into an SQL or other database query without parameter binding?",
                "Is outside input put into a shell command or process arguments where it could run other commands or add options?",
                "Is outside input evaluated as code, a template or an expression, or deserialized into arbitrary types?",
                "Is outside input used in a file path without checking that it stays inside the intended folder?",
                "Is outside input inserted into HTML or JavaScript without escaping?",
            ),
            checks(
                "secrets",
                "Secrets & leaks",
                "Is a password, API key, token or private key written literally in the code?",
                "Can a secret or personal data end up in a log, console output or error message?",
                "Is a secret stored in a file, setting or database without encryption or a credential store?",
                "Is a secret put into a URL or command line, where other programs or logs can see it?",
            ),
            checks(
                "data-loss",
                "Data loss",
                "Does this code delete files, records or other data without a confirmation or a way to restore it?",
                "Does this code overwrite or truncate existing data without a backup or an atomic replace?",
                "Could a failure partway through leave data half written, half moved or half deleted?",
                "Could a delete or update affect more than intended, such as with an empty filter, path or ID?",
                "Is an error from saving or deleting data ignored, so the caller believes it succeeded?",
            ),
            checks(
                "access",
                "Access control",
                "Does this code do a sensitive action or return private data without checking who is asking?",
                "Is a record or file looked up by an ID from the caller without checking that the caller may access it?",
                "Does this code trust a role, user ID or permission flag that the client can set?",
                "Is certificate, signature or token verification turned off or skipped?",
                "Does this code grant broader permissions or expose an endpoint more widely than it needs?",
            ),
            checks(
                "outbound",
                "Outbound data",
                "Does this code send user, project or system data to a network service the user may not expect?",
                "Is data sent over a connection without encryption?",
                "Can outside input choose the address that this code sends data or requests to?",
                "Does this code collect files, environment variables or credentials and pass them outside the program?",
            ),
            checks(
                "concurrency",
                "Concurrency & corruption",
                "Is shared mutable state read or written from several threads without synchronization?",
                "Is there a check followed by an action that another thread or process could invalidate in between?",
                "Are several related writes made without a transaction or lock, so readers can see a mix of old and new?",
                "Could locks be taken in an order that deadlocks, or be left unreleased after an error?",
            ),
            checks(
                "removed-safeguards",
                "Removed safeguards",
                "Do the removed rows (-) drop a validation or input check that the added rows do not replace?",
                "Do the removed rows (-) drop an authorization or authentication check that the added rows do not replace?",
                "Do the removed rows (-) drop error handling, a rollback or cleanup that the added rows do not replace?",
                "Do the removed rows (-) drop a confirmation, limit, timeout or lock that the added rows do not replace?",
                "Do the added rows (+) disable or weaken a safety setting, test or assertion?",
            ),
            focus(
                "focus-security",
                "Security review",
                "Look for vulnerabilities an attacker could use: injection, missing authorization, unsafe deserialization, " +
                    "path traversal, leaked secrets and weak cryptography. Say what input reaches the problem and what it allows.",
            ),
            focus(
                "focus-data",
                "Data safety",
                "Look for ways users can lose or corrupt data: deleting or overwriting without a way back, partial failures, " +
                    "ignored errors, races and broken migrations. Describe the sequence of events that causes the damage.",
            ),
            focus(
                "focus-privacy",
                "Privacy",
                "Look for personal, project or credential data that is collected, stored, logged or sent further than a user " +
                    "would expect. Name the data, where it goes and what protects it.",
            ),
            focus(
                "focus-regressions",
                "Risky changes",
                "Look for protections the change removes or weakens and for behavior that callers may not expect: dropped " +
                    "checks, new defaults, swallowed errors and incompatible data formats.",
            ),
        )

    private fun checks(
        id: String,
        name: String,
        vararg questions: String,
    ) = SafetyPreset("builtin.$id", name, SafetyPresetKind.CHECKS, questions.joinToString("\n"))

    private fun focus(
        id: String,
        name: String,
        text: String,
    ) = SafetyPreset("builtin.$id", name, SafetyPresetKind.LLM_FOCUS, text)
}
