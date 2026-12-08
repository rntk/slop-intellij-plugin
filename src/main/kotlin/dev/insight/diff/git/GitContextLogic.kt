package dev.insight.diff.git

import com.intellij.openapi.util.text.StringUtil

/** The NUL-delimited pathspec file content `git commit --pathspec-from-file --pathspec-file-nul` reads. */
internal fun commitPathspecBytes(relativePaths: List<String>): ByteArray =
    relativePaths.joinToString("") { "$it\u0000" }.toByteArray(Charsets.UTF_8)

/** [lines] as the HTML body of an error notification, one per line, with markup in them escaped. */
internal fun notificationBody(lines: List<String>): String = lines.joinToString("<br>") { StringUtil.escapeXmlEntities(it) }
