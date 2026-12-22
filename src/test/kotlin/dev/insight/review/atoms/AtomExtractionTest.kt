package dev.insight.review.atoms

import dev.insight.codereview.CodeFile
import dev.insight.diff.ReviewFile
import dev.insight.review.OutlineDeclaration
import dev.insight.review.RadarSymbolKind
import dev.insight.review.RadarSymbols
import dev.insight.review.SourceOutline
import dev.insight.review.Summary
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource
import dev.insight.review.reviewFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomExtractionTest {
    private fun file(
        path: String,
        patch: String,
        status: String = "modified",
    ) = ReviewFile(path, "/p/$path", null, status, patch, path)

    private val patch =
        """
        diff --git a/src/A.kt b/src/A.kt
        --- a/src/A.kt
        +++ b/src/A.kt
        @@ -1,3 +1,3 @@ package a
         import x
        -import y
        +import z
        @@ -10,4 +10,5 @@ fun run() {
         val a = 1
        -val b = 2
        +val b = 3
        +val c = 4
         return a
        """.trimIndent() + "\n"

    @Test fun `diff atoms carry patch rows, headers and changed weights`() {
        val atoms = diffAtoms(listOf(file("src/A.kt", patch)))
        assertEquals(2, atoms.size)
        val (imports, body) = atoms
        assertEquals(4..7, imports.rows)
        assertEquals("@@ -1,3 +1,3 @@ package a", imports.header)
        assertEquals("@@ -1,3 +1,3 @@ package a\n import x\n-import y\n+import z", imports.text)
        assertTrue(imports.trivial)
        assertEquals(2, imports.weight)
        assertEquals(AtomKind.HUNK, body.kind)
        assertEquals(8..13, body.rows)
        assertEquals("fun run() {", body.label)
        assertEquals(3, body.weight)
        assertFalse(body.trivial)
        assertEquals(" val a = 1", body.lines[1].second)
        assertEquals(9, body.lines[1].first)
    }

    @Test fun `large hunks split into parts with consecutive rows`() {
        val body = (1..5).joinToString("\n") { "+line $it" }
        val atoms = diffAtoms(listOf(file("B.kt", "@@ -0,0 +1,5 @@\n$body\n", "added")), AtomExtractOptions(maxAtomLines = 4))
        assertEquals(listOf(1..4, 5..6), atoms.map { it.rows })
        assertEquals("+line 5", atoms[1].text.lines().last())
        assertTrue(atoms[0].label.endsWith("(part 1 of 2)"))
    }

    @Test fun `hunk key ignores header line numbers`() {
        val shifted = patch.replace("@@ -10,4 +10,5 @@", "@@ -20,4 +22,5 @@")
        assertEquals(diffAtoms(listOf(file("src/A.kt", patch)))[1].key, diffAtoms(listOf(file("src/A.kt", shifted)))[1].key)
    }

    @Test fun `hunk with multiple independent changes splits into non-overlapping blocks`() {
        val multiPatch =
            """
            @@ -1,12 +1,12 @@ fun work() {
             ctx1
            -import a
            +import b
             ctx2
             ctx3
             ctx4
             ctx5
             ctx6
            -val x = 1
            +val x = 2
            +val y = 3
             ctx7
            """.trimIndent() + "\n"
        val atoms = diffAtoms(listOf(file("src/A.kt", multiPatch)))
        assertEquals(2, atoms.size)
        val (first, second) = atoms
        assertEquals("src/A.kt#1.1", first.id)
        assertEquals("src/A.kt#1.2", second.id)
        assertEquals(1..7, first.rows)
        assertEquals(8..13, second.rows)
        assertEquals(2, first.weight)
        assertTrue(first.trivial)
        assertEquals(3, second.weight)
        assertFalse(second.trivial)
        assertEquals("@@ -1,12 +1,12 @@ fun work() {", first.header)
        assertEquals("@@ -1,12 +1,12 @@ fun work() {", second.header)
        assertEquals(multiPatch.trimEnd('\n'), "${first.text}\n${second.text}")

        val merged = AtomUnit.of(atoms)
        assertEquals("fun work() {", merged.label)
    }

    @Test fun `no-newline marker stays inside a single change block`() {
        val noNewlinePatch =
            """
            @@ -1,2 +1,2 @@ fun eof()
            -old
            \ No newline at end of file
            +new
            \ No newline at end of file
            """.trimIndent() + "\n"
        val atoms = diffAtoms(listOf(file("src/A.kt", noNewlinePatch)))
        assertEquals(1, atoms.size)
        assertEquals("src/A.kt#1", atoms.single().id)
        assertEquals(2, atoms.single().weight)
    }

    private val source =
        """
        package a

        import x

        class Foo {
            val a = 1
            val b = 2
            val c = 3

            fun one() {
                println(1)
            }

            fun two() = 2
        }
        """.trimIndent()

    @Test fun `source atoms keep declarations and significant rest lines`() {
        val atoms =
            sourceAtoms(
                listOf(
                    AtomSourceFile(
                        "src/Foo.kt",
                        source,
                        listOf(AtomDeclaration("Foo.two", "function", 14..14), AtomDeclaration("Foo.one", "function", 10..12)),
                    ),
                ),
            )
        assertEquals(listOf(AtomKind.REST, AtomKind.DECLARATION, AtomKind.DECLARATION), atoms.map { it.kind })
        assertEquals(5..8, atoms[0].rows)
        assertEquals(listOf("Foo.one", "Foo.two"), atoms.drop(1).map { it.label })
        assertEquals("    fun two() = 2", atoms[2].text)
    }

    @Test fun `files without declarations become line chunks`() {
        val atoms =
            sourceAtoms(listOf(AtomSourceFile("a.txt", (1..5).joinToString("\n") { "x$it" }, null)), AtomExtractOptions(maxAtomLines = 3))
        assertEquals(listOf(1..3, 4..5), atoms.map { it.rows })
        assertTrue(atoms.all { it.kind == AtomKind.FILE })
        assertEquals(2, atoms.map { it.id }.toSet().size)
    }

    @Test fun `Python rest atoms trim comment edges and skip comment-only chunks`() {
        val source =
            AtomSourceFile(
                "src/module.py",
                listOf("first()", "# trailing", "# separator", "# separator", "# leading", "second()", "def work(): pass")
                    .joinToString("\n"),
                listOf(AtomDeclaration("work", "function", 7..7)),
            )
        val atoms = sourceAtoms(listOf(source), AtomExtractOptions(maxAtomLines = 2, minRestLines = 2))
        assertEquals(listOf(1..1, 6..6, 7..7), atoms.map { it.rows })
        assertEquals(listOf(AtomKind.REST, AtomKind.REST, AtomKind.DECLARATION), atoms.map { it.kind })
    }

    @Test fun `retention reuses summaries by content and shifts rows`() {
        val old =
            AtomUnit.of(
                sourceAtoms(
                    listOf(
                        AtomSourceFile(
                            "F.kt",
                            "fun a() {\n  work()\n}\n",
                            listOf(
                                AtomDeclaration(
                                    "a",
                                    "function",
                                    1..3,
                                ),
                            ),
                        ),
                    ),
                ),
            )
        val moved =
            AtomUnit.of(
                sourceAtoms(
                    listOf(
                        AtomSourceFile(
                            "F.kt",
                            "\n\nfun a() {\n  work()\n}\n",
                            listOf(
                                AtomDeclaration(
                                    "a",
                                    "function",
                                    3..5,
                                ),
                            ),
                        ),
                    ),
                ),
            )
        val changed =
            AtomUnit.of(
                sourceAtoms(
                    listOf(
                        AtomSourceFile(
                            "F.kt",
                            "fun a() {\n  rest()\n}\n",
                            listOf(
                                AtomDeclaration(
                                    "a",
                                    "function",
                                    1..3,
                                ),
                            ),
                        ),
                    ),
                ),
            )
        val summary = Summary(listOf(SummarySegment("Does work.", listOf(SummarySource.Rows(2, 2)))))
        val store = AtomSummaries(listOf(old)).with(mapOf(old.id to summary))

        val retained = store.retainedIn(listOf(moved))
        assertTrue(retained.complete)
        assertEquals(
            listOf(SummarySource.Rows(4, 4)),
            retained
                .summary(moved.id)!!
                .segments
                .single()
                .sources,
        )
        val evidence = AtomDocument(retained).evidence(moved.id, 0)!!
        assertEquals("  work()", evidence.text)
        assertEquals(listOf(4..4), evidence.rows)

        val stale = store.retainedIn(listOf(changed))
        assertFalse(stale.complete)
        assertNull(stale.summary(changed.id))
        assertEquals(listOf(changed), stale.missing())
    }

    @Test fun `outline atom declarations include non-callable declarations and decompose containers`() {
        val empty = RadarSymbols()

        fun decl(
            kind: RadarSymbolKind,
            name: String,
            lines: IntRange,
            children: List<OutlineDeclaration> = emptyList(),
        ) = OutlineDeclaration(kind, name, lines, 0, empty, children)

        val outline =
            SourceOutline(
                listOf(
                    decl(RadarSymbolKind.CONSTANT, "MAX_RETRIES", 1..1),
                    decl(RadarSymbolKind.TYPE_ALIAS, "UserId", 2..2),
                    decl(
                        RadarSymbolKind.CLASS,
                        "Service",
                        4..12,
                        listOf(
                            decl(RadarSymbolKind.PROPERTY, "timeout", 5..5),
                            decl(RadarSymbolKind.CONSTANT, "TAG", 6..6),
                            decl(
                                RadarSymbolKind.FUNCTION,
                                "run",
                                8..11,
                                listOf(decl(RadarSymbolKind.FUNCTION, "helper", 9..10)),
                            ),
                        ),
                    ),
                    decl(RadarSymbolKind.CLASS, "Marker", 14..14),
                ),
            )
        val declarations = outlineAtomDeclarations(outline)
        assertEquals(
            listOf(
                AtomDeclaration("MAX_RETRIES", "constant", 1..1),
                AtomDeclaration("UserId", "type alias", 2..2),
                AtomDeclaration("Service.timeout", "property", 5..5),
                AtomDeclaration("Service.TAG", "constant", 6..6),
                AtomDeclaration("Service.run", "function", 8..11),
                AtomDeclaration("Marker", "class", 14..14),
            ),
            declarations,
        )

        val text =
            listOf(
                "const val MAX_RETRIES = 3",
                "typealias UserId = String",
                "",
                "class Service {",
                "    val timeout = 10",
                "    const val TAG = \"S\"",
                "",
                "    fun run() {",
                "        fun helper() {}",
                "        helper()",
                "    }",
                "}",
                "",
                "class Marker",
            ).joinToString("\n")
        val atoms = sourceAtoms(listOf(outlineAtomSourceFile("src/Service.kt", text, outline)))
        assertEquals(
            listOf("MAX_RETRIES", "UserId", "Service.timeout", "Service.TAG", "Service.run", "Marker"),
            atoms.map { it.label },
        )
    }

    @Test fun `small 1 and 2 line unparsed gaps become rest atoms while bare container headers do not`() {
        val text =
            listOf(
                "val oneLineTop = 1",
                "fun top() {}",
                "class Box {",
                "    init { setup() }",
                "    fun work() {",
                "        step()",
                "    }",
                "}",
                "val a = 1",
                "val b = 2",
            ).joinToString("\n")
        val outline =
            SourceOutline(
                listOf(
                    OutlineDeclaration(RadarSymbolKind.FUNCTION, "top", 2..2, 0, RadarSymbols()),
                    OutlineDeclaration(
                        RadarSymbolKind.CLASS,
                        "Box",
                        3..8,
                        0,
                        RadarSymbols(),
                        listOf(
                            OutlineDeclaration(RadarSymbolKind.FUNCTION, "work", 5..7, 0, RadarSymbols()),
                        ),
                    ),
                ),
            )
        val atoms = sourceAtoms(listOf(outlineAtomSourceFile("src/Box.kt", text, outline)))
        assertEquals(
            listOf(AtomKind.REST, AtomKind.DECLARATION, AtomKind.REST, AtomKind.DECLARATION, AtomKind.REST),
            atoms.map { it.kind },
        )
        assertEquals(listOf(1..1, 2..2, 3..4, 5..7, 9..10), atoms.map { it.rows })
        assertEquals("Box.work", atoms[3].label)

        val clean =
            listOf(
                "class Clean {",
                "    fun work() {}",
                "}",
            ).joinToString("\n")
        val cleanOutline =
            SourceOutline(
                listOf(
                    OutlineDeclaration(
                        RadarSymbolKind.CLASS,
                        "Clean",
                        1..3,
                        0,
                        RadarSymbols(),
                        listOf(OutlineDeclaration(RadarSymbolKind.FUNCTION, "work", 2..2, 0, RadarSymbols())),
                    ),
                ),
            )
        val cleanAtoms = sourceAtoms(listOf(outlineAtomSourceFile("src/Clean.kt", clean, cleanOutline)))
        assertEquals(listOf(AtomKind.DECLARATION), cleanAtoms.map { it.kind })
        assertEquals(listOf(2..2), cleanAtoms.map { it.rows })
    }

    @Test fun `source atoms read their text from the file on demand and compare without it`() {
        for (text in listOf("fun a() {\n}\nval x = 1\n\n", "fun a() {\n}\nval x = 1", "fun a() {\r\n}\r\nval x = 1\r\n")) {
            var reads = 0
            val file =
                CodeFile.deferred(
                    path = "A.kt",
                    absolutePath = "/p/A.kt",
                    fingerprint = reviewFingerprint("code", "A.kt", text),
                    chunks = emptyList(),
                    stamp = 1L,
                    length = text.length.toLong(),
                    fileTypeName = "Kotlin",
                    lineCount = text.removeSuffix("\n").count { it == '\n' } + 1,
                    textLength = text.length,
                    utf8Size = text.length,
                    store = null,
                ) {
                    reads++
                    text
                }
            val declarations = listOf(AtomDeclaration("a", "function", 1..2))
            val atoms = sourceAtoms(listOf(AtomSourceFile("A.kt", text, declarations, source = file)))
            val held = sourceAtoms(listOf(AtomSourceFile("A.kt", text, declarations)))
            // Building atoms from already-read text must not read the deferred file again.
            assertEquals(0, reads)
            file.dropText()
            reads = 0

            assertEquals(held, atoms)
            assertEquals(held.map { it.key to it.textLength }, atoms.map { it.key to it.textLength })
            assertEquals(0, reads)
            assertEquals(held.map { it.text }, atoms.map { it.text })
            // Rows of a file with CR separators cannot be sliced as atoms number them, so those atoms keep their text.
            assertEquals(if ('\r' in text) 0 else 1, reads)
        }
    }

    @Test fun `source atoms do not fail when a deferred file changes before sourceAtoms runs`() {
        val text = "fun a() {\n}\nval x = 1\n"
        var diskText = text
        var reads = 0
        val file =
            CodeFile.deferred(
                path = "A.kt",
                absolutePath = "/p/A.kt",
                fingerprint = reviewFingerprint("code", "A.kt", text),
                chunks = emptyList(),
                stamp = 1L,
                length = text.length.toLong(),
                fileTypeName = "Kotlin",
                lineCount = 3,
                textLength = text.length,
                utf8Size = text.length,
                store = null,
            ) {
                reads++
                diskText
            }
        // Simulate eviction and disk edit between reading text and calling sourceAtoms.
        file.dropText()
        diskText += "// changed\n"
        val declarations = listOf(AtomDeclaration("a", "function", 1..2))
        val atoms = sourceAtoms(listOf(AtomSourceFile("A.kt", text, declarations, source = file)))
        assertEquals(0, reads)
        assertEquals(2, atoms.size)

        // CRLF text keeps inline text and never reads the changed deferred file either.
        val crlf = "fun a() {\r\n}\r\n"
        val crlfFile =
            CodeFile.deferred(
                path = "B.kt",
                absolutePath = "/p/B.kt",
                fingerprint = reviewFingerprint("code", "B.kt", crlf),
                chunks = emptyList(),
                stamp = 1L,
                length = crlf.length.toLong(),
                fileTypeName = "Kotlin",
                lineCount = 2,
                textLength = crlf.length,
                utf8Size = crlf.length,
                store = null,
            ) {
                reads++
                null
            }
        val crlfAtoms = sourceAtoms(listOf(AtomSourceFile("B.kt", crlf, declarations, source = crlfFile)))
        assertEquals(0, reads)
        assertEquals("fun a() {\n}", crlfAtoms.single().text)
    }

    @Test fun `diff atoms slice the last hunk with and without a trailing newline`() {
        val rows = "@@ -1,2 +1,2 @@\n-a\n+b\n c"
        for (text in listOf(rows, rows + "\n", rows + "\n\n")) {
            val atom = diffAtoms(listOf(file("A.kt", text))).single()
            assertEquals(evidenceLines(text).joinToString("\n"), atom.text)
            assertEquals(atom.text.length, atom.textLength)
        }
    }
}
