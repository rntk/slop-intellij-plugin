package dev.insight.codereview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage

class CodeWordsTest {
    @Test
    fun testCountsEveryWordOfTwoOrMoreCharactersAndTheFilesOfTheMostFrequent() {
        val words =
            codeWords(
                listOf(
                    codeFile("a.kt", "val total = load(x)\nval count = total + 1\n"),
                    codeFile("b.kt", "val other = total\n"),
                ),
                limit = 3,
            )
        assertEquals(listOf("total", "val", "count"), words.words.map { it.word })
        assertEquals(CodeWord("total", 3, mapOf("a.kt" to 2, "b.kt" to 1)), words.words[0])
        assertEquals(CodeWord("count", 1, mapOf("a.kt" to 1)), words.words[2])
        assertEquals("single letters are not counted", 9, words.totalWords)
        assertEquals(5, words.distinctWords)
    }

    @Test
    fun testCloudPlacesFrequentWordsInTheMiddleWithoutOverlap() {
        val files = (1..60).map { i -> codeFile("f$i.kt", "common ".repeat(40) + "word$i ".repeat(1 + i % 5)) }
        val cloud = CodeWordCloud(codeWords(files), 1000, 600) { _, _ -> }.apply { setSize(preferredSize) }
        cloud.paint(BufferedImage(cloud.width, cloud.height, BufferedImage.TYPE_INT_ARGB).createGraphics())
        val placed = cloud.placedWords()
        assertEquals(61, placed.size)
        placed.values.forEachIndexed { i, a -> placed.values.drop(i + 1).forEach { b -> assertFalse(a.intersects(b)) } }
        placed.values.forEach { assertTrue(it.toString(), it.x >= 0 && it.y >= 0 && it.maxX <= 1000 && it.maxY <= 600) }
        assertTrue(placed.getValue("common").contains(500, 300))
    }

    @Test
    fun testKeyboardMovesBetweenWordsAndEnterOpensTheCurrentOneLikeAClick() {
        val files = (1..5).map { i -> codeFile("f$i.kt", "common ".repeat(10) + "word$i ") }
        val opened = mutableListOf<String>()
        val cloud = CodeWordCloud(codeWords(files), 1000, 600) { word, _ -> opened += word.word }.apply { setSize(preferredSize) }

        fun press(action: String) = cloud.actionMap.get(action).actionPerformed(java.awt.event.ActionEvent(cloud, 0, action))
        assertTrue(cloud.isFocusable)
        press("insight.item.activate")
        assertTrue("nothing is current before the first move", opened.isEmpty())
        press("insight.item.next")
        assertTrue(
            cloud.accessibleContext.accessibleDescription,
            cloud.accessibleContext.accessibleDescription.startsWith("common, 50 times in 5 files, 1 of 6."),
        )
        press("insight.item.activate")
        assertEquals(listOf("common"), opened)
        press("insight.item.last")
        press("insight.item.activate")
        assertEquals(2, opened.size)
        press("insight.item.next")
        press("insight.item.activate")
        assertEquals("stops at the end", opened[opened.size - 2], opened.last())
    }
}
