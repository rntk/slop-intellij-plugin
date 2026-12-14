package dev.insight.review.ui

import dev.insight.codereview.CodeFile
import dev.insight.diff.ReviewFile
import dev.insight.review.AtomGrouping
import dev.insight.review.ReviewTopics
import dev.insight.review.atoms.AtomEntry
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.atoms.diffAtoms
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomsRailPlanTest {
    @Test
    fun `filtering viewed files recomputes group ranges and keeps the pending files`() {
        val viewed = CodeFile("a.kt", "/repo/a.kt", "")
        val mixed = CodeFile("b.kt", "/repo/b.kt", "")
        val pending = CodeFile("c.kt", "/repo/c.kt", "")
        val files = listOf(pending, viewed, mixed)
        val topics = ReviewTopics(files, mapOf(viewed.path to "Other", mixed.path to "Core > UI > Swing > Layout"))
        val card = AtomsContent(files, null, topics, grouping = AtomGrouping.GROUPING)

        val plan = atomsRailPlan(card, showOnlyUnviewed = true, marks = mapOf(viewed.path to true, mixed.path to null))

        assertEquals(listOf(mixed, pending), plan.outline.files)
        assertEquals(3, plan.depth)
        assertEquals(
            listOf("group:0:core", "group:1:core > ui", "group:2:core > ui > swing", "group:pending"),
            plan.items.map { it.name },
        )
        assertEquals(listOf(0..0, 0..0, 0..0, 1..1), plan.items.map { it.first..it.last })
        assertTrue(plan.items.last().placeholder)

        val ungrouped = atomsRailPlan(card, showOnlyUnviewed = true, marks = mapOf(viewed.path to true, mixed.path to true))

        assertEquals(listOf(pending), ungrouped.outline.files)
        assertEquals(0, ungrouped.depth)
        assertTrue(ungrouped.items.isEmpty())
    }

    @Test
    fun `atom topic cards span consecutive atoms per level and break at files without atoms`() {
        val a =
            ReviewFile("a.kt", "/repo/a.kt", null, "modified", "@@ -1,1 +1,1 @@ fun one\n-x\n+y\n@@ -20,1 +20,1 @@ fun two\n-x\n+y\n", "a")
        val b = ReviewFile("b.kt", "/repo/b.kt", null, "modified", "@@ -5,1 +5,1 @@ fun three\n-x\n+y\n", "b")
        val empty = ReviewFile("c.kt", "/repo/c.kt", null, "modified", "", "c")
        val d = ReviewFile("d.kt", "/repo/d.kt", null, "modified", "@@ -5,1 +5,1 @@ fun four\n-x\n+y\n", "d")
        val files = listOf(a, b, empty, d)
        val units = diffAtoms(files).map { AtomUnit.of(listOf(it)) }
        val entries = units.groupBy({ it.path }, { AtomEntry(it, null) })
        val (one, two) = units.filter { it.path == a.path }.sortedBy { it.rows.first }
        val three = units.single { it.path == b.path }
        val four = units.single { it.path == d.path }
        val labels =
            mapOf(
                one.key to "Core > Syntax > Grammar",
                two.key to "Core > Syntax > Tokens",
                three.key to "Core > Output",
                four.key to "Core > Output",
            )

        val rail = atomTopicRail(files, { entries[it].orEmpty() }, labels)

        assertEquals(3, rail.depth)

        fun units(item: DocumentColumnsPanel.RailItem) = (item.anchor as AtomTopicSpan).slots.map { it.entry.unit }
        assertEquals(
            listOf(
                Triple(0, "Core", listOf(one, two, three)),
                Triple(1, "Syntax", listOf(one, two)),
                Triple(2, "Grammar", listOf(one)),
                Triple(2, "Tokens", listOf(two)),
                Triple(1, "Output", listOf(three)),
                // The file without atoms between b.kt and d.kt ends every run.
                Triple(0, "Core", listOf(four)),
                Triple(1, "Output", listOf(four)),
            ),
            rail.items.map { Triple(it.level, it.title, units(it)) },
        )
        assertEquals(listOf(0..1, 0..0, 0..0, 0..0, 1..1, 3..3, 3..3), rail.items.map { it.first..it.last })
        assertEquals(
            rail.items.size,
            rail.items
                .map { it.key }
                .toSet()
                .size,
        )

        val pending = atomTopicRail(files, { entries[it].orEmpty() }, mapOf(one.key to "Core > Syntax"))

        assertEquals(2, pending.depth)
        assertEquals(
            listOf(
                Triple(0, false, listOf(one)),
                Triple(1, false, listOf(one)),
                Triple(1, true, listOf(two, three)),
                Triple(1, true, listOf(four)),
            ),
            pending.items.map { Triple(it.level, it.placeholder, units(it)) },
        )
        assertTrue(atomTopicRail(files, { entries[it].orEmpty() }, emptyMap()).items.isEmpty())
    }

    @Test
    fun `atom topics keep the file order and ignore file topic depth`() {
        val a = ReviewFile("a.kt", "/repo/a.kt", null, "modified", "@@ -1,1 +1,1 @@ fun one\n-x\n+y\n", "a")
        val b = ReviewFile("b.kt", "/repo/b.kt", null, "modified", "@@ -1,1 +1,1 @@ fun two\n-x\n+y\n", "b")
        val files = listOf(a, b)
        val units = diffAtoms(files).map { AtomUnit.of(listOf(it)) }
        val entries = units.groupBy({ it.path }, { AtomEntry(it, null) })
        val topics = ReviewTopics(files, mapOf(a.path to "Z > Last", b.path to "A > First > Deep"))
        val card =
            AtomsContent(
                files,
                null,
                topics,
                grouping = AtomGrouping.ATOM_TOPICS,
                atomTopics = units.associate { it.key to "Core > Shared" },
            )

        val plan = atomsRailPlan(card, showOnlyUnviewed = false, marks = emptyMap(), atomEntries = { entries[it].orEmpty() })

        assertEquals(listOf(b, a), plan.outline.files)
        assertEquals(2, plan.depth)
        assertEquals(listOf("Core", "Shared"), plan.items.map { it.title })
        assertEquals(listOf("2 atoms", "2 atoms"), plan.items.map { it.countText })
    }
}
