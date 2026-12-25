package dev.insight.model

enum class SummaryKind(
    val id: String,
) {
    ROOT("root"),
    DIRECTORY("directory"),
    GROUP("group"),
    FILE("file"),
    CHUNK("chunk"),
}

/** Maps an empty directory path to [SummaryKind.ROOT], leaving all other kinds unchanged. */
internal fun normalizeSummaryKind(
    path: String,
    kind: SummaryKind,
): SummaryKind = if (kind == SummaryKind.DIRECTORY && path.isEmpty()) SummaryKind.ROOT else kind
