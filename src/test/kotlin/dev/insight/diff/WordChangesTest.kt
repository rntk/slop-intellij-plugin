package dev.insight.diff

import dev.insight.model.ReviewFile
import dev.insight.review.ui.paintedImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import kotlin.math.roundToInt

class WordChangesTest {
    private fun file(
        path: String,
        patch: String,
    ) = ReviewFile(path, "/$path", null, "modified", patch, path)

    @Test
    fun testCountsOnlyRemovedAndAddedLinesOfEveryHunk() {
        val changes =
            wordChanges(
                listOf(
                    file("a.kt", "@@ -1,3 +1,3 @@\n context stays\n-val oldName = load()\n+val newName = load()\n"),
                    file("b.kt", "@@ -1,1 +1,2 @@\n+val newName = 2\n+x\n"),
                ),
            )
        val byWord = changes.words.associateBy { it.word }
        assertNull("context lines are not counted", byWord["context"])
        assertNull("single letters are not counted", byWord["x"])
        assertEquals(WordChange("oldName", 1, 0, setOf("a.kt")), byWord["oldName"])
        assertEquals(WordChange("newName", 0, 2, setOf("a.kt", "b.kt")), byWord["newName"])
        assertEquals(WordChange("val", 1, 2, setOf("a.kt", "b.kt")), byWord["val"])
        assertEquals(3, changes.removedWords)
        assertEquals(5, changes.addedWords)
        assertTrue(changes.side(byWord.getValue("oldName")) < 0.5)
        assertTrue(changes.side(byWord.getValue("newName")) > 0.5)
    }

    @Test
    fun testPlacesWordsBySideWithoutOverlap() {
        val files = listOf(file("a.kt", "@@ -1,2 +1,2 @@\n" + (1..80).joinToString("") { "-removed$it common\n+added$it common\n" }))
        val chart = WordChangeChart(wordChanges(files), 1200, 800) {}.apply { setSize(preferredSize) }
        chart.paint(BufferedImage(chart.width, chart.height, BufferedImage.TYPE_INT_ARGB).createGraphics())
        val placed = chart.placedWords()
        assertTrue("placed ${placed.size} of 161, chart ${chart.width}x${chart.height}", placed.size > 100)
        placed.values.forEachIndexed { i, a -> placed.values.drop(i + 1).forEach { b -> assertFalse(a.intersects(b)) } }
        val middle = chart.width / 2
        assertTrue(placed.getValue("removed1").centerX < middle)
        assertTrue(placed.getValue("added1").centerX > middle)
        assertTrue(placed.getValue("common").let { it.x < middle && it.x + it.width > middle })
    }

    @Test
    fun testWordsOfOneSideStayOnThatSideWhenTheOtherHasNoWords() {
        val added = wordChanges(listOf(file("a.kt", "@@ -0,0 +1,40 @@\n" + (1..40).joinToString("") { "+val added$it = shared\n" })))
        assertEquals(0, added.removedWords)
        added.words.forEach { assertTrue("${it.word} at ${added.side(it)}", added.side(it) > 0.5) }
        val removed = wordChanges(listOf(file("a.kt", "@@ -1,40 +0,0 @@\n" + (1..40).joinToString("") { "-val removed$it = shared\n" })))
        removed.words.forEach { assertTrue("${it.word} at ${removed.side(it)}", removed.side(it) < 0.5) }

        val chart = WordChangeChart(added, 1000, 600) {}.apply { setSize(preferredSize) }
        chart.paint(BufferedImage(chart.width, chart.height, BufferedImage.TYPE_INT_ARGB).createGraphics())
        val placed = chart.placedWords()
        assertTrue(placed.isNotEmpty())
        placed.forEach { (word, bounds) -> assertTrue("$word at $bounds", bounds.x >= chart.width / 2) }
    }

    @Test
    fun testLineCountsIncludeBlankAndPunctuationLinesAndIgnoreHeadersContextAndTheWordLimit() {
        val changes =
            wordChanges(
                listOf(
                    file(
                        "a.kt",
                        "diff --git a/a.kt b/a.kt\n--- a/a.kt\n+++ b/a.kt\n" +
                            "@@ -1,3 +1,4 @@\n context ignored\n-oldWord oldWord\n-\n+newWord\n+\n+{}\n" +
                            "\\ No newline at end of file\n@@ -10 +11 @@\n-x\n+123\n",
                    ),
                    file("b.kt", "--- /dev/null\n+++ b/b.kt\n@@ -0,0 +1,2 @@\n+otherName\n+}\n"),
                ),
                limit = 1,
            )
        assertEquals(listOf("oldWord"), changes.words.map { it.word })
        assertEquals(ChangedLineCounts(deleted = 3, added = 6), changes.lines)
    }

    @Test
    fun testLineCountsHandleEmptyAndOneSidedChanges() {
        assertEquals(ChangedLineCounts(), wordChanges(emptyList()).lines)
        assertEquals(ChangedLineCounts(), wordChanges(listOf(file("image.png", "Binary files differ"))).lines)
        assertEquals(ChangedLineCounts(0, 2), wordChanges(listOf(file("a.kt", "@@ -0,0 +1,2 @@\n+\n+}\n"))).lines)
        assertEquals(ChangedLineCounts(2, 0), wordChanges(listOf(file("a.kt", "@@ -1,2 +0,0 @@\n-\n-}\n"))).lines)
    }

    @Test fun testWordsRemovedAndAddedEquallyOftenAreMatched() {
        val changes =
            wordChanges(
                listOf(
                    file(
                        "a.kt",
                        "@@ -1,6 +1,6 @@\n-catch one\n-catch two\n-catch gone\n" + "+catch one\n+catch two\n+catch fresh\n+fresh\n",
                    ),
                ),
            )
        // catch 3/3, one 1/1, two 1/1 are matched; gone is removed only; fresh is added twice.
        assertEquals(WordBalance(removed = 1, matched = 5, added = 2), changes.balance)
    }

    @Test fun testMatchedCountsFrequencyAndIgnoresTheSurplus() {
        val balance = wordChanges(listOf(file("a.kt", "@@ -1 +1 @@\n-catch catch catch catch catch\n+catch catch\n"))).balance
        assertEquals(WordBalance(removed = 3, matched = 2, added = 0), balance)
    }

    @Test fun testMatchedWordsAreCountedBeyondTheListedWords() {
        val body = (1..10).joinToString("") { "-word$it\n+word$it\n" }
        val changes = wordChanges(listOf(file("a.kt", "@@ -1,10 +1,10 @@\n$body")), limit = 3)
        assertEquals(3, changes.words.size)
        assertEquals(WordBalance(0, 10, 0), changes.balance)
        assertEquals(1.0, changes.balance.matchedShare, 0.0)
    }

    @Test fun testMatchedShareOfRealChangesAndNoChange() {
        assertEquals(0.0, wordChanges(listOf(file("a.kt", "@@ -1 +1 @@\n-oldWord\n+newWord\n"))).balance.matchedShare, 0.0)
        assertEquals(WordBalance(0, 0, 0), wordChanges(emptyList()).balance)
        assertEquals(0.0, WordBalance(0, 0, 0).matchedShare, 0.0)
        assertEquals(0.5, WordBalance(1, 1, 1).matchedShare, 1e-9)
    }

    @Test fun testBalanceChartPaintsRemovedMatchedAndAddedInProportion() {
        val chart = WordBalanceChart(WordBalance(removed = 20, matched = 70, added = 10), 600).apply { setSize(preferredSize) }
        val image = chart.paintedImage()
        // A row near the bar's lower edge, clear of the labels: each segment is one run of a single colour.
        val y = chart.height - 9
        val runs = mutableListOf<Pair<Int, Int>>()
        for (x in 0 until chart.width) {
            val rgb = image.getRGB(x, y)
            if (runs.lastOrNull()?.first == rgb) runs[runs.lastIndex] = rgb to runs.last().second + 1 else runs += rgb to 1
        }
        val bar = runs.drop(1).dropLast(1)
        assertEquals("removed, matched, added: $runs", 3, bar.map { it.first }.distinct().size)
        val width = bar.sumOf { it.second }.toDouble()
        assertEquals(listOf(20, 70, 10), bar.map { (it.second * 100 / width).roundToInt() })
    }
}
