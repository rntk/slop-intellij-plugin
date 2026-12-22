package dev.insight.review

/** A file under review: a changed file of a diff, or a source file in scope. Summary trees and topics see only this. */
interface ReviewSource {
    val path: String
    val absolutePath: String

    /** The project file this source shows; differs from [path] when the source is part of a file, such as one declaration. */
    val filePath: String get() = path

    /** Complete snapshot text for a source review; null when the evidence is a diff instead. */
    val text: String? get() = null

    /** Whether reading snapshot text may require disk I/O or decompression. */
    val textNeedsMaterialization: Boolean get() = false

    /** Snapshot metrics used by charts without having to materialize the source text. */
    val lineCount: Int get() = sourceLineCount(text)
    val utf8Size: Int get() = text?.toByteArray(Charsets.UTF_8)?.size ?: 0

    /** PSI counts for this captured text, or null for an unsupported language. */
    val symbolCounts: RadarSymbols? get() = null

    /** Equal while the evidence for this file is unchanged, so its summary or topic can be kept. */
    val fingerprint: String

    /**
     * Equal while the reviewed content is unchanged, even when [fingerprint] differs because the snapshot stopped or resumed
     * keeping the full text. Identifies what the user attached to the file: notes, open tabs and reviewed marks. Results that
     * may have read the full text are keyed by [fingerprint].
     */
    val contentFingerprint: String get() = fingerprint

    /** Short dimmed facts for a reader, such as `modified` and `renamed from x`. */
    val facts: List<String>
}

/**
 * A source whose evidence is a unified patch instead of its text. Shared views paint, trace and open it through this;
 * diff's `ReviewFile` implements it.
 */
interface PatchSource : ReviewSource {
    val patch: String
    val previousPath: String?

    /** The snapshot's sides; null when unavailable, so lines are numbered in the patch. */
    val before: String?
    val after: String?

    /** The snapshot text a whole-file view opens: before for a deleted file, else after; null when unavailable. */
    val fullFileText: String?
}

/** The file's reviewable evidence: the unified patch for a [PatchSource], or the snapshot [ReviewSource.text]. */
val ReviewSource.evidenceText: String? get() = if (this is PatchSource) patch else text

/** Counts snapshot or patch rows, ignoring the empty row after a trailing newline. */
internal fun sourceLineCount(text: String?): Int =
    if (text.isNullOrEmpty()) 0 else text.count { it == '\n' } + if (text.endsWith('\n')) 0 else 1
