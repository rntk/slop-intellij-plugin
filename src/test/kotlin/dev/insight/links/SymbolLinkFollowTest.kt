package dev.insight.links

import org.junit.Assert.assertEquals
import org.junit.Test

class SymbolLinkFollowTest {
    private fun candidate(
        path: String,
        line: Int = 1,
    ) = SymbolCandidate("run", null, null, path, "/p/$path", line)

    private val first = candidate("a.kt")
    private val second = candidate("a.kt", 5)
    private val other = candidate("b.kt")

    private fun follow(
        ranked: List<SymbolCandidate>,
        picked: SymbolCandidate? = null,
        byFile: Boolean = false,
    ): List<String> {
        val events = mutableListOf<String>()
        val openFile: (SymbolCandidateFile) -> Unit = { file -> events += "file ${file.path} ${file.candidates.map { it.line }}" }
        SymbolLinkNavigator.followRanked(
            "run",
            ranked,
            notice = { events += it },
            preferred = { picked },
            open = { events += "open ${it.path}:${it.line}" },
            openFile = openFile.takeIf { byFile },
            askSymbol = { events += "ask ${it.size} symbols" },
            askFile = { files, _ -> events += "ask ${files.map { it.path }}" },
        )
        return events
    }

    @Test fun `a miss is reported`() {
        assertEquals(listOf("No declaration of run found in project sources"), follow(emptyList()))
    }

    @Test fun `the only declaration opens without asking`() {
        assertEquals(listOf("open a.kt:1"), follow(listOf(first)))
        assertEquals(listOf("open a.kt:1"), follow(listOf(first), byFile = true))
    }

    @Test fun `several declarations are listed unless the view prefers one`() {
        assertEquals(listOf("ask 2 symbols"), follow(listOf(first, other)))
        assertEquals(listOf("open b.kt:1"), follow(listOf(first, other), picked = other))
    }

    @Test fun `per file following hands over the whole file`() {
        assertEquals(listOf("file a.kt [1, 5]"), follow(listOf(first, second), byFile = true))
        assertEquals(listOf("ask [a.kt, b.kt]"), follow(listOf(first, other), byFile = true))
        assertEquals(listOf("file a.kt [1, 5]"), follow(listOf(first, second, other), picked = second, byFile = true))
    }
}
