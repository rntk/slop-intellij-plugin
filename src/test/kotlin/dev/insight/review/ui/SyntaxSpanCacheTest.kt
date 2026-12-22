package dev.insight.review.ui

import dev.insight.review.wall.WallSpan
import dev.insight.review.wall.WallStyle
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SyntaxSpanCacheTest {
    private val a = SyntaxKey("A", "1")
    private val b = SyntaxKey("A", "2")
    private val c = SyntaxKey("B", "1")
    private val plain = SyntaxSpans(null)
    private val span = WallSpan(0, 1, WallStyle(null))

    @Test
    fun `byte budget evicts the least recently used version and counts spans`() {
        val cache = SyntaxSpanCache(maxBytes = 650)
        val styled = SyntaxSpans(listOf(listOf(span, span)))
        cache[a] = plain
        cache[b] = plain
        assertSame(plain, cache[a])
        cache[c] = styled
        assertNull(cache[b])
        assertSame(plain, cache[a])
        assertSame(styled, cache[c])
    }

    @Test
    fun `oversized replacement drops stale spans without evicting other files`() {
        val cache = SyntaxSpanCache(maxBytes = 500)
        cache[a] = plain
        cache[b] = plain
        cache[a] = SyntaxSpans(List(10) { listOf(span) })
        assertNull(cache[a])
        cache[c] = plain
        assertSame(plain, cache[b])
        assertSame(plain, cache[c])
        cache.clear()
        assertNull(cache[b])
        assertNull(cache[c])
    }
}
