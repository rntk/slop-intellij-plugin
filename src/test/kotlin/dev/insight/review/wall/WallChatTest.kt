package dev.insight.review.wall

import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.awt.Dimension

class WallChatTest {
    @Test
    fun aChatIsNamedByItsFirstQuestion() {
        assertEquals("New chat", wallChatTitle(listOf(ChatMessage(ChatRole.NOTICE, "Ask about a.kt"))))
        assertEquals("Why is old removed?", wallChatTitle(listOf(ChatMessage(ChatRole.USER, "Why is old removed?"))))
        assertEquals("Why does this ch…", wallChatTitle(listOf(ChatMessage(ChatRole.USER, "Why does this\n change the loader?")), max = 17))
    }

    @Test
    fun resizeEdgeDetectionFollowsAnchor() {
        assertNull(wallChatResizeEdge(398, 200, 400, 340, 6, WallChatResizeAnchor.NONE))
        assertNull(wallChatResizeEdge(-1, 200, 400, 340, 6, WallChatResizeAnchor.TOP_LEFT))

        // TOP_LEFT exposes right, bottom, and bottom-right corner
        assertEquals(WallChatResizeEdge.RIGHT, wallChatResizeEdge(398, 150, 400, 340, 6, WallChatResizeAnchor.TOP_LEFT))
        assertEquals(WallChatResizeEdge.BOTTOM, wallChatResizeEdge(150, 338, 400, 340, 6, WallChatResizeAnchor.TOP_LEFT))
        assertEquals(WallChatResizeEdge.BOTTOM_RIGHT, wallChatResizeEdge(390, 330, 400, 340, 6, WallChatResizeAnchor.TOP_LEFT))
        assertNull(wallChatResizeEdge(2, 150, 400, 340, 6, WallChatResizeAnchor.TOP_LEFT))

        // TOP_RIGHT exposes left, bottom, and bottom-left corner
        assertEquals(WallChatResizeEdge.LEFT, wallChatResizeEdge(2, 150, 400, 340, 6, WallChatResizeAnchor.TOP_RIGHT))
        assertEquals(WallChatResizeEdge.BOTTOM, wallChatResizeEdge(200, 338, 400, 340, 6, WallChatResizeAnchor.TOP_RIGHT))
        assertEquals(WallChatResizeEdge.BOTTOM_LEFT, wallChatResizeEdge(8, 332, 400, 340, 6, WallChatResizeAnchor.TOP_RIGHT))
        assertNull(wallChatResizeEdge(398, 150, 400, 340, 6, WallChatResizeAnchor.TOP_RIGHT))
    }

    @Test
    fun resizedSizeSupportsLeftwardExpansionAndClamping() {
        assertEquals(
            Dimension(460, 340),
            wallChatResizedSize(
                400,
                340,
                WallChatResizeEdge.RIGHT,
                dx = 60,
                dy = 40,
                minWidth = 280,
                minHeight = 220,
                maxWidth = 800,
                maxHeight = 700,
            ),
        )
        assertEquals(
            Dimension(480, 340),
            wallChatResizedSize(
                400,
                340,
                WallChatResizeEdge.LEFT,
                dx = -80,
                dy = 40,
                minWidth = 280,
                minHeight = 220,
                maxWidth = 800,
                maxHeight = 700,
            ),
        )
        assertEquals(
            Dimension(450, 410),
            wallChatResizedSize(
                400,
                340,
                WallChatResizeEdge.BOTTOM_LEFT,
                dx = -50,
                dy = 70,
                minWidth = 280,
                minHeight = 220,
                maxWidth = 800,
                maxHeight = 700,
            ),
        )
        assertEquals(
            Dimension(280, 220),
            wallChatResizedSize(
                400,
                340,
                WallChatResizeEdge.BOTTOM_RIGHT,
                dx = -300,
                dy = -300,
                minWidth = 280,
                minHeight = 220,
                maxWidth = 800,
                maxHeight = 700,
            ),
        )
        assertEquals(
            Dimension(800, 700),
            wallChatResizedSize(
                400,
                340,
                WallChatResizeEdge.BOTTOM_RIGHT,
                dx = 900,
                dy = 900,
                minWidth = 280,
                minHeight = 220,
                maxWidth = 800,
                maxHeight = 700,
            ),
        )
    }
}
