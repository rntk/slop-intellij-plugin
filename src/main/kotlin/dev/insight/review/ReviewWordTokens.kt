package dev.insight.review

private val WORD = Regex("[\\p{L}_$][\\p{L}\\p{N}_$]*")

internal fun reviewWordTokens(
    text: CharSequence,
    startIndex: Int = 0,
): Sequence<String> = WORD.findAll(text, startIndex).map { it.value }.filter { it.length >= 2 }
