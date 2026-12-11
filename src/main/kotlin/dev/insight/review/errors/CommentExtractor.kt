package dev.insight.review.errors

import com.intellij.openapi.progress.ProgressManager
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiDocCommentBase
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiRecursiveElementWalkingVisitor

private const val MAX_COMMENT_SUMMARY_CHARS = 90
private val COMMENT_WHITESPACE = Regex("\\s+")
private val TRAILING_COMMENT_MARKER = Regex("""(?:\*/|-->|-\}|\*\)|\"\"\"|''')$""")
private val LEADING_COMMENT_MARKER = Regex("""^(?:/\*\*+|/\*!|/\*|///|//!|//|<!--|\{-|\(\*|\"\"\"|'''|#|--|\*+)""")

private data class RawComment(
    val startOffset: Int,
    val endOffset: Int,
    val startLine: Int,
    val endLine: Int,
    val kind: ErrorHandlingKind,
    val isBlock: Boolean,
    val standalone: Boolean,
    val inDiff: Boolean,
)

/**
 * Extracts all comments and doc comments from [file]'s PSI tree, merging consecutive standalone
 * single-line comments of the same kind and diff status into a single [ErrorHandlingRange].
 */
fun findComments(
    file: PsiFile,
    isInDiff: (IntRange) -> Boolean = { false },
): List<ErrorHandlingRange> {
    val fileText = file.text
    if (fileText.isEmpty()) return emptyList()
    val lines = LineMapper(fileText)
    val collected = mutableListOf<RawComment>()

    file.accept(
        object : PsiRecursiveElementWalkingVisitor() {
            override fun visitElement(element: PsiElement) {
                ProgressManager.checkCanceled()
                if (element is PsiComment) {
                    val range = element.textRange
                    if (!range.isEmpty) {
                        val kind = if (isDocComment(element)) ErrorHandlingKind.DOC_COMMENT else ErrorHandlingKind.COMMENT
                        val isBlock = isBlockComment(element.text)
                        val (startLine, endLine) = lines.rangeLines(range)
                        val standalone = isStandaloneOnLine(fileText, range.startOffset)
                        collected +=
                            RawComment(
                                startOffset = range.startOffset,
                                endOffset = range.endOffset,
                                startLine = startLine,
                                endLine = endLine,
                                kind = kind,
                                isBlock = isBlock,
                                standalone = standalone,
                                inDiff = isInDiff(startLine..endLine),
                            )
                    }
                    // Do not recurse into doc-comment children or nested comments.
                    return
                }
                super.visitElement(element)
            }
        },
    )

    if (collected.isEmpty()) return emptyList()

    val merged = ArrayList<RawComment>(collected.size)
    for (next in collected) {
        val prev = merged.lastOrNull()
        if (prev != null && canMerge(prev, next, fileText)) {
            merged[merged.lastIndex] = prev.copy(endOffset = next.endOffset, endLine = next.endLine)
        } else {
            merged += next
        }
    }

    return merged.map { comment ->
        val label =
            when {
                comment.kind == ErrorHandlingKind.DOC_COMMENT -> "doc comment"
                comment.isBlock -> "block comment"
                else -> "line comment"
            }
        ErrorHandlingRange(
            startLine = comment.startLine,
            endLine = comment.endLine,
            kind = comment.kind,
            label = label,
            summary = commentSummary(fileText.substring(comment.startOffset, comment.endOffset)),
            inDiff = comment.inDiff,
        )
    }
}

private fun canMerge(
    prev: RawComment,
    next: RawComment,
    fileText: String,
): Boolean =
    !prev.isBlock &&
        !next.isBlock &&
        prev.kind == next.kind &&
        prev.inDiff == next.inDiff &&
        prev.standalone &&
        next.standalone &&
        next.startLine == prev.endLine + 1 &&
        prev.endOffset <= next.startOffset &&
        isOnlyWhitespace(fileText, prev.endOffset, next.startOffset)

private fun isDocComment(comment: PsiComment): Boolean {
    if (comment is PsiDocCommentBase) return true
    val tokenName =
        comment.node
            ?.elementType
            ?.toString()
            .orEmpty()
    return tokenName.contains("DOC_COMMENT") || tokenName.contains("KDOC") || tokenName.contains("JSDOC")
}

private fun isBlockComment(text: String): Boolean {
    val trimmed = text.trim()
    return (trimmed.length >= 4 && trimmed.startsWith("/*") && trimmed.endsWith("*/")) ||
        (trimmed.length >= 7 && trimmed.startsWith("<!--") && trimmed.endsWith("-->")) ||
        (trimmed.length >= 4 && trimmed.startsWith("{-") && trimmed.endsWith("-}")) ||
        (trimmed.length >= 4 && trimmed.startsWith("(*") && trimmed.endsWith("*)"))
}

private fun isStandaloneOnLine(
    text: CharSequence,
    startOffset: Int,
): Boolean {
    var i = startOffset - 1
    while (i >= 0) {
        val ch = text[i]
        if (ch == '\n' || ch == '\r') return true
        if (ch != ' ' && ch != '\t') return false
        i--
    }
    return true
}

private fun isOnlyWhitespace(
    text: CharSequence,
    startOffset: Int,
    endOffset: Int,
): Boolean {
    for (i in startOffset until endOffset) {
        val ch = text[i]
        if (ch != ' ' && ch != '\t' && ch != '\r' && ch != '\n') return false
    }
    return true
}

/**
 * Extracts a concise single-line summary from a comment or docstring, stripping leading and trailing
 * comment delimiters and collapsing whitespace.
 */
fun commentSummary(text: String): String {
    var fallback = ""
    var cleanedFirst = ""
    for (rawLine in text.lineSequence()) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) continue
        if (fallback.isEmpty()) fallback = trimmed
        val stripped =
            trimmed
                .replace(TRAILING_COMMENT_MARKER, "")
                .trim()
                .replace(LEADING_COMMENT_MARKER, "")
                .trim()
        if (stripped.isNotEmpty()) {
            cleanedFirst = stripped
            break
        }
    }
    val chosen = (cleanedFirst.ifEmpty { fallback }).replace(COMMENT_WHITESPACE, " ").trim()
    if (chosen.length <= MAX_COMMENT_SUMMARY_CHARS) return chosen
    return chosen.take(MAX_COMMENT_SUMMARY_CHARS - 1).trimEnd() + "…"
}
