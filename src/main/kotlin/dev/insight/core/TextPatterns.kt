package dev.insight.core

/** A run of whitespace; compiled once instead of per call. */
val WHITESPACE_RUN = Regex("\\s+")

/** A run of `/`, for collapsing `a//b` to `a/b`; compiled once instead of per call. */
val SLASH_RUN = Regex("/+")
