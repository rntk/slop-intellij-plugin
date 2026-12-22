package dev.insight.review

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceGapsTest {
    @Test
    fun `trivial line predicate recognizes blanks, punctuation, imports, package, and comments`() {
        assertTrue(isTrivialSourceLine(""))
        assertTrue(isTrivialSourceLine("   \t  "))
        assertTrue(isTrivialSourceLine("  }  "))
        assertTrue(isTrivialSourceLine("});"))
        assertTrue(isTrivialSourceLine("package com.example"))
        assertTrue(isTrivialSourceLine("import com.example.Foo"))
        assertTrue(isTrivialSourceLine("// comment"))
        assertTrue(isTrivialSourceLine("/* block"))
        assertTrue(isTrivialSourceLine("* doc"))
        assertTrue(isTrivialSourceLine("@file:JvmName(\"A\")"))
        assertFalse(isTrivialSourceLine("val x = 1"))
        assertFalse(isTrivialSourceLine("class Foo {"))
    }

    @Test
    fun `leading asterisks are a comment only when alone or followed by whitespace or a slash`() {
        listOf("*", "  *  ", "* doc", "   * @param x", "*\ttabbed", "*/", "**/", "****").forEach {
            assertTrue(it, isTrivialSourceLine(it))
        }
        listOf("*p = value", "    *count++", "**pp = q", "*(p + 1) = 0", "*this = other;").forEach {
            assertFalse(it, isTrivialSourceLine(it))
        }
    }

    @Test
    fun `from is trivial only as a Python import`() {
        listOf(
            "from os import path",
            "    from . import helpers",
            "from ..pkg.sub import (",
            "from package . module import name",
            "from . module import name",
            "from typing import(",
            "from module import *",
            "from module import \\",
        ).forEach {
            assertTrue(it, isTrivialSourceLine(it, "module.py"))
        }
        listOf(
            "from here on we retry",
            "from = start",
            "from + offset",
            "from x imports y",
            "from a.b select c",
            "from package . module importish name",
        ).forEach {
            assertFalse(it, isTrivialSourceLine(it, "module.py"))
        }
    }

    @Test
    fun `a gap made only of pointer writes is reported`() {
        val lines = listOf("void reset(int *p, int **pp) {", "*p = 0;", "*count++;", "**pp = p;", "}")
        assertEquals(listOf(2..4), findSourceGaps(lines, listOf(1..1, 5..5), sourcePath = "reset.c"))
    }

    @Test
    fun `empty, blank, and fully covered files return no gaps`() {
        assertEquals(emptyList<IntRange>(), findSourceGaps(emptyList(), emptyList()))
        assertEquals(emptyList<IntRange>(), findSourceGaps(listOf("", "  ", "// c"), emptyList()))
        assertEquals(emptyList<IntRange>(), findSourceGaps(listOf("a", "b", "c"), listOf(1..3)))
    }

    @Test
    fun `finds gaps before, between, and after occupied ranges and trims trivial edges`() {
        val lines =
            listOf(
                "package a",
                "",
                "val top = 1",
                "// comment",
                "fun one() {",
                "    work()",
                "}",
                "",
                "val mid1 = 2",
                "val mid2 = 3",
                "",
                "fun two() = 4",
                "// trailing comment",
                "val bottom = 5",
                "}",
            )
        val gaps = findSourceGaps(lines, listOf(5..7, 12..12))
        assertEquals(listOf(3..3, 9..10, 14..14), gaps)
    }

    @Test
    fun `ignored lines are skipped when alone but kept for context when significant lines exist`() {
        val bareContainer =
            listOf(
                "class EmptyHeader {",
                "    fun only() {}",
                "}",
            )
        assertEquals(emptyList<IntRange>(), findSourceGaps(bareContainer, listOf(2..2), ignoredLines = setOf(1)))

        val containerWithField =
            listOf(
                "class WithField {",
                "    val state = 1",
                "    fun only() {}",
                "}",
            )
        assertEquals(listOf(1..2), findSourceGaps(containerWithField, listOf(3..3), ignoredLines = setOf(1)))
    }

    @Test
    fun `respects minSignificantLines, bounds clamping, overlapping occupied ranges, and maxLines chunking`() {
        val lines = (1..10).map { "val x$it = $it" }
        assertEquals(
            listOf(1..1, 7..8),
            findSourceGaps(
                lines,
                occupied = listOf(2..4, 3..6, 9..15),
                minSignificantLines = 1,
            ),
        )
        assertEquals(
            listOf(7..8),
            findSourceGaps(
                lines,
                occupied = listOf(2..6, 9..10),
                minSignificantLines = 2,
            ),
        )
        assertEquals(
            listOf(3..4, 5..6, 7..7),
            findSourceGaps(
                lines,
                occupied = listOf(1..2, 8..10),
                bounds = 3..9,
                maxLines = 2,
            ),
        )
        assertEquals(emptyList<IntRange>(), findSourceGaps(lines, emptyList(), bounds = 12..15))
    }

    @Test
    fun `trims and omits trivial chunks after applying the significance threshold to the whole gap`() {
        val lines = listOf("one()", "// trailing", "", "// separate chunk", "", "two()")
        assertEquals(
            listOf(1..1, 6..6),
            findSourceGaps(lines, emptyList(), minSignificantLines = 2, maxLines = 2),
        )
    }

    @Test
    fun `keeps ignored headers only in chunks with other significant lines`() {
        val lines = listOf("class Outer {", "// header comment", "class Inner {", "setup()")
        assertEquals(
            listOf(3..4),
            findSourceGaps(lines, emptyList(), ignoredLines = setOf(1, 3), maxLines = 2),
        )
    }

    @Test
    fun `hash comments are trivial in Python while directives remain significant elsewhere`() {
        val lines = listOf("   # if condition", "run()", "  # endif")
        assertEquals(listOf(2..2), findSourceGaps(lines, emptyList(), sourcePath = "module.py"))
        assertEquals(emptyList<IntRange>(), findSourceGaps(lines, listOf(2..2), sourcePath = "module.pyi"))
        assertEquals(listOf(1..3), findSourceGaps(lines, emptyList(), sourcePath = "feature.cpp"))
    }

    @Test
    fun `partition boundaries split uncovered ranges before checking significance`() {
        val lines = listOf("before()", "inside()", "selected()", "after()", "outside()")
        val occupied = listOf(3..3)
        val boundaries = setOf(2, 3, 6)
        assertEquals(
            listOf(1..1, 2..2, 4..5),
            findSourceGaps(lines, occupied, splitBefore = boundaries),
        )
        assertEquals(
            listOf(4..5),
            findSourceGaps(lines, occupied, minSignificantLines = 2, splitBefore = boundaries),
        )
    }
}
