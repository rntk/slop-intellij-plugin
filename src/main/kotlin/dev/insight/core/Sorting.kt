package dev.insight.core

/**
 * Like [sortedBy], but computes each element's key once instead of on every comparison. Use it when the key is costly,
 * such as a [com.intellij.openapi.vfs.VirtualFile] path (built from its parent chain) or a relative path. Stable.
 */
inline fun <T, K : Comparable<K>> Iterable<T>.sortedByKeyOnce(crossinline key: (T) -> K): List<T> =
    map { it to key(it) }.sortedBy { it.second }.map { it.first }
