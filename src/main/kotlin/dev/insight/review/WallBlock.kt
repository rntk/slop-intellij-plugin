package dev.insight.review

/**
 * One painted row of a wall block. Diff rows keep `git diff`'s `+`, `-` or space marker in [text] and their line on each side in
 * [old] and [new]; a [Kind.SOURCE] row is a plain file line whose number, [new], is painted in a gutter before it.
 */
internal data class WallLine(
    val kind: Kind,
    val text: String,
    val old: Int? = null,
    val new: Int? = null,
) {
    /** How a row paints: hunk headers and notes muted, added and removed rows tinted, context and source rows plain. */
    enum class Kind { HUNK, CONTEXT, ADDED, REMOVED, NOTE, SOURCE }

    companion object {
        /** Line [number] of a source file, with tabs expanded so monospace columns line up. */
        fun source(
            number: Int,
            text: String,
        ) = WallLine(Kind.SOURCE, text.replace("\t", "    "), new = number)
    }
}

/**
 * One file of a wall: its [path], which keys its place, state and chats; the [title] its header names, folder muted; quiet
 * [stats] after it, such as a diff's line counts; and the rows to paint.
 */
internal data class WallBlock
    @JvmOverloads
    constructor(
        val path: String,
        val title: String,
        /** Painted after the title, such as `+3 −1`; empty for none. */
        val stats: String,
        val lines: List<WallLine>,
        /** Rows cut by the line cap; the client's own view of the file shows them. */
        val hiddenLines: Int,
        /** The cut rows the client still has, which the skim column shows after [lines]; empty when it has none. */
        val more: List<WallLine> = emptyList(),
        /** Loads additional cut rows up to [maxSkimLines] when rows exist beyond [lines] and [more]. */
        val loadMore: ((maxSkimLines: Int) -> WallBlock)? = null,
    ) {
        override fun equals(other: Any?): Boolean =
            this === other ||
                (
                    other is WallBlock &&
                        path == other.path &&
                        title == other.title &&
                        stats == other.stats &&
                        lines == other.lines &&
                        hiddenLines == other.hiddenLines &&
                        more == other.more
                )

        override fun hashCode(): Int {
            var result = path.hashCode()
            result = 31 * result + title.hashCode()
            result = 31 * result + stats.hashCode()
            result = 31 * result + lines.hashCode()
            result = 31 * result + hiddenLines
            result = 31 * result + more.hashCode()
            return result
        }
    }
