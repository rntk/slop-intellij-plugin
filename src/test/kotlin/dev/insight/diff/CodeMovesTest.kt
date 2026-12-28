package dev.insight.diff

import dev.insight.callgraph.LineChange
import dev.insight.model.ReviewFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Dimension
import java.awt.Point
import java.awt.event.ActionEvent
import java.awt.image.BufferedImage
import javax.swing.JViewport
import javax.swing.SwingUtilities

class CodeMovesTest {
    private val validate =
        """
        fun validate(order: Order): List<String> {
            val errors = mutableListOf<String>()
            if (order.items.isEmpty()) errors += "no items"
            if (order.total < 0) errors += "negative total"
            return errors
        }
        """.trimIndent()
    private val map =
        """
        fun toDto(order: Order): OrderDto {
            val lines = order.items.map { LineDto(it.sku, it.count) }
            return OrderDto(order.id, lines, order.total)
        }
        """.trimIndent()
    private val keep =
        """
        class OrderService(private val repository: Repository) {
            fun save(order: Order) = repository.save(order)
        }
        """.trimIndent()

    /** A file whose zero-based lines [removed] were deleted. */
    private fun modified(
        path: String,
        before: String,
        removed: IntRange,
    ): ReviewFile {
        val old = before.lines()
        val after = (old.take(removed.first) + old.drop(removed.last + 1)).joinToString("\n") + "\n"
        return changed(path, before + "\n", after, listOf(LineChange(removed.first, removed.last + 1, removed.first, removed.first)))
    }

    private fun changed(
        path: String,
        before: String,
        after: String,
        changes: List<LineChange>,
    ) = ReviewFile(path, "/$path", null, "modified", reviewPatch(before, after, changes), path, before, after)

    private fun added(
        path: String,
        text: String,
        status: String = "added",
    ) = ReviewFile(
        path,
        "/$path",
        null,
        status,
        reviewPatch("", text + "\n", listOf(LineChange(0, 0, 0, text.lines().size))),
        path,
        "",
        text + "\n",
    )

    private fun deleted(
        path: String,
        text: String,
    ) = ReviewFile(
        path,
        "/$path",
        null,
        "deleted",
        reviewPatch(text + "\n", "", listOf(LineChange(0, text.lines().size, 0, 0))),
        path,
        text + "\n",
        "",
    )

    @Test fun testASplitFileReportsEachDestinationWithItsShare() {
        val before = listOf(keep, validate, map).joinToString("\n")
        val source = modified("src/OrderService.kt", before, 3 until 3 + validate.lines().size + map.lines().size)
        val moves = codeMoves(listOf(source, added("src/OrderValidator.kt", "package app\n\n$validate"), added("src/OrderMapper.kt", map)))
        val file = moves.sources.single()
        assertEquals("src/OrderService.kt", file.path)
        assertEquals(listOf("src/OrderValidator.kt", "src/OrderMapper.kt"), file.targets.map { it.path })
        // Closing braces and the package line are not significant.
        assertEquals(listOf(5, 3), file.targets.map { it.lines })
        assertEquals(10, file.lines)
        assertEquals(file.removed, file.moved)
        assertEquals(0, file.deleted)
        assertEquals(2, file.stayed)
        assertEquals(0.5, file.share(file.targets.first().lines), 1e-6)
        val block =
            file.targets
                .first()
                .blocks
                .single()
        assertEquals(4..8, block.fromLines)
        assertEquals(3..7, block.toLines)
        assertEquals(listOf("src/OrderMapper.kt", "src/OrderValidator.kt"), moves.destinations)
    }

    @Test fun testReindentedCodeStillMatchesAndADeletedFileCanBeTheSource() {
        val nested = "object Holder {\n" + validate.lines().joinToString("\n") { "    $it" } + "\n}"
        val moves = codeMoves(listOf(deleted("a/Old.kt", validate), added("b/New.kt", nested)))
        val file = moves.sources.single()
        assertEquals("a/Old.kt", file.path)
        assertEquals(1.0, file.share(file.moved), 1e-6)
        assertEquals(
            2..6,
            file.targets
                .single()
                .blocks
                .single()
                .toLines,
        )
    }

    @Test fun testAnEditedLineInsideAMovedBlockKeepsOneBlock() {
        val edited = validate.replace("if (order.total < 0) errors += \"negative total\"", "errors += checkTotal(order)")
        val file = codeMoves(listOf(deleted("Old.kt", validate), added("New.kt", edited))).sources.single()
        val block =
            file.targets
                .single()
                .blocks
                .single()
        assertEquals(1..5, block.fromLines)
        assertEquals(4, block.lines)
        assertEquals(1, file.deleted)
    }

    @Test fun testBoilerplateShortRunsAndMovesWithinOneFileAreIgnored() {
        val boilerplate = "import a.b.C\nimport a.b.D\n\n}\n}\n"
        assertTrue(codeMoves(listOf(deleted("A.kt", boilerplate), added("B.kt", boilerplate))).sources.isEmpty())
        assertTrue(codeMoves(listOf(deleted("A.kt", "return x\nreturn y"), added("B.kt", "return x\nreturn y"))).sources.isEmpty())
        val within = changed("A.kt", "$validate\n$keep\n", "$keep\n$validate\n", listOf(LineChange(0, 6, 0, 0), LineChange(9, 9, 3, 9)))
        assertEquals(5, patchSides(within.patch).added.size)
        assertTrue(codeMoves(listOf(within)).sources.isEmpty())
    }

    @Test fun testEachAddedLineIsClaimedOnce() {
        val moves = codeMoves(listOf(deleted("A.kt", validate), deleted("B.kt", validate), added("C.kt", validate, "untracked")))
        assertEquals(listOf("A.kt"), moves.sources.map { it.path })
    }

    @Test fun testSharedCommentHeadersAndCommonCodeDoNotStartAMove() {
        val header =
            "// Copyright 2024 Example Corporation and its contributors\n// Licensed under the Apache License, Version 2.0\n" +
                "// You may not use this file except in compliance with the License\n// See the LICENSE file in the project root"
        assertTrue(
            codeMoves(listOf(deleted("Old.kt", "$header\nfun old() = 1"), added("New.kt", "$header\nfun new() = 2"))).sources.isEmpty(),
        )
        val common =
            "val logger = LoggerFactory.getLogger(javaClass)\nval clock = Clock.systemUTC()\nval registry = MetricsRegistry.global()"
        val targets = (1..3).map { added("T$it.kt", "class T$it {\n$common\n}") }
        assertTrue(codeMoves(listOf(deleted("A.kt", common)) + targets).sources.isEmpty())
        // The same lines inside a move still count, so the header travels with the code below it.
        val file = codeMoves(listOf(deleted("Old.kt", "$header\n$validate"), added("New.kt", "$header\n$validate"))).sources.single()
        assertEquals(
            1..9,
            file.targets
                .single()
                .blocks
                .single()
                .fromLines,
        )
    }

    @Test fun testRenamedIdentifiersInsideAMoveStillMatch() {
        val collect =
            """
            fun collect(order: Order): List<String> {
                val errors = mutableListOf<String>()
                if (order.items.isEmpty()) errors += "no items"
                if (order.total < 0) errors += "negative total"
                if (order.customer == null) errors += "no customer"
                return errors
            }
            """.trimIndent()
        val file =
            codeMoves(listOf(deleted("Old.kt", collect), added("New.kt", "class Checks {\n${collect.replace("errors", "problems")}\n}")))
                .sources
                .single()
        val block =
            file.targets
                .single()
                .blocks
                .single()
        assertEquals(1..6, block.fromLines)
        assertEquals(2..7, block.toLines)
        assertEquals(6, block.lines)
        // Similar lines alone do not start a move.
        val renamed = validate.lines().drop(1).joinToString("\n")
        assertTrue(codeMoves(listOf(deleted("Old.kt", renamed), added("New.kt", renamed.replace("errors", "problems")))).sources.isEmpty())
        assertTrue(similar("val errors = mutableListOf<String>()", "val problems = mutableListOf<String>()"))
        assertFalse(similar("return errors", "return x + 1"))
    }

    @Test fun testAContinuationBeatsALongerRunThatCannotStartAMove() {
        val tail = "logger.info(\"validated order\")\nmetrics.count(\"orders.validated\")"
        val source = deleted("A.kt", "$validate\n$tail")
        val destination = added("B.kt", "$validate\naudit.record(order)\n${tail.lines().first()}")
        val moves = codeMoves(listOf(source, destination, added("C.kt", tail)))
        val block =
            moves.sources
                .single()
                .targets
                .single()
                .blocks
                .single()
        assertEquals("B.kt", block.to)
        assertEquals(1..7, block.fromLines)
        assertEquals(6, block.lines)
    }

    @Test fun testCommonLinesDoNotStartRunsButExtendThem() {
        val common = "return result"
        val noise = List(3000) { common }.joinToString("\n")
        assertTrue(codeMoves(listOf(deleted("A.kt", noise), added("B.kt", noise))).sources.isEmpty())
        val body = "fun total(items: List<Item>): Int {\nvar result = items.sumOf { it.price * it.count }\n$common\n}"
        val block =
            codeMoves(
                listOf(deleted("A.kt", body), added("B.kt", "$noise\n$body")),
            ).sources.single().targets.single().blocks.single()
        assertEquals(1..3, block.fromLines)
        assertEquals(3001..3003, block.toLines)
    }

    @Test fun testPatchSidesNumberLinesOnTheirOwnSide() {
        val sides = patchSides("@@ -3,3 +3,4 @@\n context line\n-removed line\n+added line one\n+  added   line two\n context end\n")
        assertEquals(listOf(PatchLine(4, "removed line")), sides.removed)
        assertEquals(listOf(PatchLine(4, "added line one"), PatchLine(5, "added line two")), sides.added)
    }

    @Test fun testChartModesPlaceEveryFileAndPaint() {
        val before = listOf(keep, validate, map).joinToString("\n")
        val moves =
            codeMoves(
                listOf(
                    modified("src/OrderService.kt", before, 3 until 3 + validate.lines().size + map.lines().size),
                    added("src/OrderValidator.kt", validate),
                    added("src/OrderMapper.kt", map),
                ),
            )
        val selected = mutableListOf<MoveSelection>()
        val focused = mutableListOf<String>()
        val all = CodeMoveChart(moves, null, 900, { selected += it }, { focused += it }).apply { setSize(preferredSize) }
        assertEquals(1, all.nodes.count { it.left })
        assertEquals(2, all.links.size)
        val mapper = MoveSelection("src/OrderService.kt", "src/OrderMapper.kt")
        assertEquals(mapper, all.nodes.single { it.label.startsWith("OrderMapper.kt") }.selection)
        click(
            all,
            all.nodes
                .single { it.left }
                .bounds
                .let { java.awt.Point(it.centerX.toInt(), it.centerY.toInt()) },
        )
        assertEquals(listOf("src/OrderService.kt"), focused)
        val link = all.links.single { it.selection == mapper }
        click(all, java.awt.Point(all.width / 2, (link.from.y + link.to.y) / 2))
        assertEquals(listOf(mapper), selected)
        val fan = CodeMoveChart(moves, "src/OrderService.kt", 900, { selected += it }, { focused += it }).apply { setSize(preferredSize) }
        assertEquals(
            listOf("OrderValidator.kt", "OrderMapper.kt", "Stayed"),
            fan.nodes.filterNot { it.left }.map { it.label.substringAfter("  ") },
        )
        assertTrue(
            fan.nodes
                .filterNot { it.left }
                .first()
                .label
                .startsWith("50%"),
        )
        val stayed = fan.nodes.single { it.label.endsWith("Stayed") }
        assertEquals(MoveSelection("src/OrderService.kt", null, SourcePart.STAYED), stayed.selection)
        fan.selected = mapper
        listOf(all, fan).forEach { chart ->
            val graphics = BufferedImage(chart.width, chart.height, BufferedImage.TYPE_INT_ARGB).createGraphics()
            try {
                chart.paint(graphics)
            } finally {
                graphics.dispose()
            }
        }
    }

    @Test fun testRowsInPatchFindLinesOfEitherSide() {
        val patch = "--- a/A.kt\n+++ b/A.kt\n@@ -3,3 +3,3 @@\n three\n-four\n+FOUR\n five\n@@ -20,2 +20,1 @@\n-twenty\n last\n"
        assertEquals(listOf(5, 7), rowsInPatch(patch, before = true, 4..5))
        assertEquals(listOf(6), rowsInPatch(patch, before = false, 4..4))
        assertEquals(listOf(9), rowsInPatch(patch, before = true, 20..20))
        assertEquals(emptyList<Int>(), rowsInPatch(patch, before = true, 10..12))
    }

    @Test fun testKeyboardVisitsFilesThenLinesAndActivatesLikeAClick() {
        val before = listOf(keep, validate, map).joinToString("\n")
        val moves =
            codeMoves(
                listOf(
                    modified("src/OrderService.kt", before, 3 until 3 + validate.lines().size + map.lines().size),
                    added("src/OrderValidator.kt", validate),
                    added("src/OrderMapper.kt", map),
                ),
            )
        val selected = mutableListOf<MoveSelection>()
        val focused = mutableListOf<String>()
        val chart = CodeMoveChart(moves, null, 900, { selected += it }, { focused += it }).apply { setSize(preferredSize) }

        fun press(action: String) = chart.actionMap.get(action).actionPerformed(java.awt.event.ActionEvent(chart, 0, action))
        assertTrue(chart.isFocusable)
        press("insight.item.next")
        press("insight.item.activate")
        assertEquals("the first item is a source file", listOf("src/OrderService.kt"), focused)
        assertTrue(chart.accessibleContext.accessibleDescription.startsWith("before file OrderService.kt"))
        press("insight.item.last")
        press("insight.item.activate")
        assertEquals(chart.links.last().selection, selected.single())
        assertTrue(chart.accessibleContext.accessibleDescription.contains("of ${chart.nodes.size + chart.links.size}."))
        chart.paint(BufferedImage(chart.width, chart.height, BufferedImage.TYPE_INT_ARGB).createGraphics())
    }

    @Test fun testViewedShortcutUsesTheFileUnderAStationaryPointerAfterScrolling() {
        val before = listOf(keep, validate, map).joinToString("\n")
        val moves =
            codeMoves(
                listOf(
                    modified("src/OrderService.kt", before, 3 until 3 + validate.lines().size + map.lines().size),
                    added("src/OrderValidator.kt", validate),
                    added("src/OrderMapper.kt", map),
                ),
            )
        val viewport = JViewport()
        val marked = mutableListOf<String>()
        val pointer = Point()
        val chart =
            CodeMoveChart(
                moves,
                null,
                900,
                {},
                {},
                marks = ViewedMarks({ false }, { paths, _ -> marked += paths }),
                pointerPosition = { SwingUtilities.convertPoint(viewport, pointer, it) },
            )
        val (first, second) = chart.nodes.filterNot { it.left }
        viewport.view = chart
        viewport.viewSize = chart.preferredSize
        viewport.extentSize = Dimension(chart.preferredSize.width, first.bounds.height)
        pointer.setLocation(first.bounds.x + 2, first.bounds.height / 2)

        fun press() = chart.actionMap.get("move-chart-viewed").actionPerformed(ActionEvent(chart, 0, null))
        viewport.viewPosition = Point(0, first.y - pointer.y)
        press()
        viewport.viewPosition = Point(0, second.y - pointer.y)
        press()
        assertEquals(listOf(first.selection!!.target, second.selection!!.target), marked)
    }

    @Test fun testOriginalFileNamesAreNotShortenedOrClippedInEitherMode() {
        val longName = "VeryLongOriginalOrderProcessingService.kt"
        val longPath = "packages/billing/src/main/kotlin/com/example/$longName"
        val before = listOf(keep, validate, map).joinToString("\n")
        val moves =
            codeMoves(
                listOf(
                    modified(longPath, before, 3 until 3 + validate.lines().size + map.lines().size),
                    added("packages/billing/src/main/kotlin/com/example/OrderValidator.kt", validate),
                ),
            )
        val all = CodeMoveChart(moves, null, 300, {}, {})
        val leftAll = all.nodes.single { it.left }
        assertTrue(leftAll.label.startsWith("$longName  "))
        assertFalse(leftAll.label.contains("/"))
        assertFalse(leftAll.label.contains("…"))
        assertTrue(leftAll.bounds.x > 0)
        assertTrue(all.preferredSize.width > 300)

        val fan = CodeMoveChart(moves, longPath, 300, {}, {})
        val leftFan = fan.nodes.single { it.left }
        assertEquals(longName, leftFan.label)
        assertTrue(leftFan.bounds.x > 0)
        assertTrue(fan.preferredSize.width > 300)
    }

    @Test fun testDestinationFileNamesAreNotClippedInEitherMode() {
        val longName = "VeryLongDestinationOrderValidationService.kt"
        val longPath = "packages/billing/src/main/kotlin/com/example/$longName"
        val moves =
            codeMoves(
                listOf(
                    modified("packages/billing/Old.kt", "$keep\n$validate", 3 until 3 + validate.lines().size),
                    added(longPath, validate),
                ),
            )
        val all = CodeMoveChart(moves, null, 300, {}, {})
        val right = all.nodes.single { !it.left }
        assertTrue(right.label.startsWith("$longName  "))
        assertFalse(right.label.contains("…"))
        assertTrue(right.bounds.x + right.bounds.width <= all.preferredSize.width)

        val fan = CodeMoveChart(moves, "packages/billing/Old.kt", 300, {}, {})
        assertTrue(fan.nodes.filterNot { it.left }.any { it.label.endsWith("  $longName") })
        assertTrue(fan.nodes.filterNot { it.left }.none { it.label.contains("…") })
        assertTrue(fan.nodes.filterNot { it.left }.all { it.bounds.x + it.bounds.width <= fan.preferredSize.width })
    }

    @Test fun testDuplicateOriginalFileNamesIncludeParentDirectory() {
        val billingService = "packages/billing/OrderService.kt"
        val shippingService = "packages/shipping/OrderService.kt"
        val allMoves =
            codeMoves(
                listOf(
                    modified(billingService, "$keep\n$validate", 3 until 3 + validate.lines().size),
                    added("packages/billing/OrderValidator.kt", validate),
                    modified(shippingService, "$keep\n$map", 3 until 3 + map.lines().size),
                    added("packages/shipping/OrderMapper.kt", map),
                ),
            )
        val all = CodeMoveChart(allMoves, null, 900, {}, {})
        val leftLabels = all.nodes.filter { it.left }.map { it.label.substringBefore("  ") }
        assertEquals(setOf("billing/OrderService.kt", "shipping/OrderService.kt"), leftLabels.toSet())
        assertTrue(leftLabels.none { it.contains("packages/") || it.contains("…") })

        val fanMoves =
            codeMoves(
                listOf(
                    modified(billingService, "$keep\n$validate", 3 until 3 + validate.lines().size),
                    added(shippingService, validate),
                ),
            )
        val fan = CodeMoveChart(fanMoves, billingService, 900, {}, {})
        val leftFan = fan.nodes.single { it.left }
        assertEquals("billing/OrderService.kt", leftFan.label)
        val rightTargets = fan.nodes.filterNot { it.left }.map { it.label.substringAfter("  ") }
        assertTrue("shipping/OrderService.kt" in rightTargets)
        assertTrue(rightTargets.none { it.contains("packages/") })
    }

    @Test fun testWithoutViewedFiltersSourcesAndDestinationsAndPreservesDeleted() {
        val blockAB = MovedBlock("A.kt", "B.kt", 1..5, 1..5, 5)
        val blockAC = MovedBlock("A.kt", "C.kt", 6..9, 1..4, 4)
        val blockDA = MovedBlock("D.kt", "A.kt", 1..3, 1..3, 3)
        val blockEB = MovedBlock("E.kt", "B.kt", 1..10, 6..15, 10)
        val blockEF = MovedBlock("E.kt", "F.kt", 11..12, 1..2, 2)
        val moves =
            CodeMoves(
                listOf(
                    FileMoves(
                        "E.kt",
                        lines = 20,
                        removed = 14,
                        targets = listOf(MoveTarget("B.kt", listOf(blockEB)), MoveTarget("F.kt", listOf(blockEF))),
                    ),
                    FileMoves(
                        "A.kt",
                        lines = 15,
                        removed = 11,
                        targets = listOf(MoveTarget("B.kt", listOf(blockAB)), MoveTarget("C.kt", listOf(blockAC))),
                    ),
                    FileMoves("D.kt", lines = 6, removed = 3, targets = listOf(MoveTarget("A.kt", listOf(blockDA)))),
                ),
            )

        // Hiding B keeps A->C and E->F with their original deleted counts, and re-sorts A (4 lines) ahead of E (2 lines).
        val withoutB = moves.withoutViewed { it == "B.kt" }
        assertEquals(listOf("A.kt", "D.kt", "E.kt"), withoutB.sources.map { it.path })
        val a = withoutB.sources.single { it.path == "A.kt" }
        assertEquals(listOf("C.kt"), a.targets.map { it.path })
        assertEquals(4, a.moved)
        assertEquals(2, a.deleted)
        val e = withoutB.sources.single { it.path == "E.kt" }
        assertEquals(listOf("F.kt"), e.targets.map { it.path })
        assertEquals(2, e.moved)
        assertEquals(2, e.deleted)

        // Hiding source A drops A itself and removes D->A, leaving D with no targets so D is omitted too.
        val withoutA = moves.withoutViewed { it == "A.kt" }
        assertEquals(listOf("E.kt"), withoutA.sources.map { it.path })
    }

    @Test fun testSetMovesAcceptsOnlyCurrentSnapshot() {
        val state = DiffReviewState()
        val firstFiles = listOf(deleted("Old.kt", validate), added("New.kt", validate))
        state.update(ReviewSnapshot(firstFiles, emptyList()))
        assertNull(state.foundMoves)

        val firstMoves = codeMoves(firstFiles)
        assertTrue(state.setMoves(firstFiles, firstMoves))
        assertSame(firstMoves, state.foundMoves)

        state.update(ReviewSnapshot(firstFiles.take(1), emptyList()))
        assertNull(state.foundMoves)
        assertFalse(state.setMoves(firstFiles, firstMoves))
        assertNull(state.foundMoves)
    }

    private fun click(
        chart: CodeMoveChart,
        point: java.awt.Point,
    ) = chart.dispatchEvent(
        java.awt.event.MouseEvent(
            chart,
            java.awt.event.MouseEvent.MOUSE_CLICKED,
            0,
            0,
            point.x,
            point.y,
            1,
            false,
            java.awt.event.MouseEvent.BUTTON1,
        ),
    )
}
