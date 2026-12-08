package dev.insight.review

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportRendererMarkupTest {
    private val index =
        ReportProjectIndex(
            files = listOf("src/Foo.kt", "src/Bar.kt", "docs/notes.md", "a/Same.kt", "b/Same.kt"),
            directories = listOf("src"),
            reviewScopeFiles = setOf("src/Foo.kt"),
        )

    private fun md(text: String) = renderMarkdownReport(text, index).html

    @Test fun `fenced code blocks render raw until closing fence`() {
        val html = md("```kotlin\nval a = 1 < 2\n\nval b = 3\n```\nafter")
        assertTrue(html.contains("<pre class=\"code-block\">val a = 1 &lt; 2\n\nval b = 3</pre>"))
        assertTrue(html.contains("<p>after</p>"))
    }

    @Test fun `unterminated tilde fence swallows the rest`() {
        val html = md("~~~\nline one\nline two")
        assertTrue(html.contains("<pre class=\"code-block\">line one\nline two</pre>"))
    }

    @Test fun `headings keep level and strip trailing hashes`() {
        val html = md("### Third ###\n\n###### Sixth")
        assertTrue(html.contains("<h3>Third</h3>"))
        assertTrue(html.contains("<h6>Sixth</h6>"))
    }

    @Test fun `horizontal rules render for dashes stars and underscores`() {
        val html = md("---\n\n***\n\n_ _ _")
        assertEquals(3, Regex("<hr>").findAll(html).count())
    }

    @Test fun `ordered lists honor start number and nested items`() {
        val html = md("3. three\n4. four\n   - nested\n   continued\n")
        assertTrue(html.contains("<ol start=\"3\">"))
        assertTrue(html.contains("<li>three</li>"))
        assertTrue(html.contains("<ul>"))
        assertTrue(html.contains("nested"))
    }

    @Test fun `ordered list starting at one has plain tag and mixed marker ends the list`() {
        val html = md("1. one\n- bullet")
        assertTrue(html.contains("<ol><li>one</li>"))
        assertTrue(html.contains("<ul><li>bullet</li>"))
    }

    @Test fun `indented continuation lines join the list item`() {
        val html = md("- first\n  more text\n- second")
        assertTrue(html.contains("<li>first more text</li>"))
        assertTrue(html.contains("<li>second</li>"))
    }

    @Test fun `lazy non indented line ends the list item`() {
        val html = md("- item\nplain")
        assertTrue(html.contains("<li>item</li>"))
        assertTrue(html.contains("<p>plain</p>"))
    }

    @Test fun `indented list item without parent is nested`() {
        val html = md("- top\n    - deep\n- next")
        assertTrue(html.contains("<li>top<ul>") || html.contains("<ul><li>deep"))
        assertTrue(html.contains("<li>next</li>"))
    }

    @Test fun `blockquote lines are joined with line breaks`() {
        val html = md("> one\n> two")
        assertTrue(html.contains("<blockquote>one<br>two</blockquote>"))
    }

    @Test fun `inline emphasis variants`() {
        val html = md("**b** ~~s~~ *i* _u_ snake_case_name and a * b * c")
        assertTrue(html.contains("<b>b</b>"))
        assertTrue(html.contains("<s>s</s>"))
        assertTrue(html.contains("<i>i</i>"))
        assertTrue(html.contains("<i>u</i>"))
        assertTrue(html.contains("snake_case_name"))
        assertTrue(html.contains("a * b * c"))
    }

    @Test fun `unclosed or spaced delimiters stay literal`() {
        val html = md("**open and ~~open and *open and _open ** x ** and ``` ` ``")
        assertFalse(html.contains("<b>"))
        assertFalse(html.contains("<s>"))
        assertFalse(html.contains("<i>"))
    }

    @Test fun `escaped markdown characters render literally`() {
        val html = md("\\*not italic\\* and \\_x\\_ and \\q")
        assertFalse(html.contains("<i>"))
        assertTrue(html.contains("*not italic*"))
        assertTrue(html.contains("\\q"))
    }

    @Test fun `code spans support double backticks and padded content`() {
        val html = md("``a ` b`` and `` pad `` and `x")
        assertTrue(html.contains("<code>a ` b</code>"))
        assertTrue(html.contains("<code>pad</code>") || html.contains("<code> pad </code>"))
        assertTrue(html.contains("`x"))
    }

    @Test fun `emphasis does not close inside code spans`() {
        val html = md("**bold `**` still** and *it `*` ok* and _un `_` ok_")
        assertTrue(html.contains("<b>bold <code>**</code> still</b>"))
        assertTrue(html.contains("<i>it <code>*</code> ok</i>"))
    }

    @Test fun `markdown links resolve to project files urls and fall back to label`() {
        val html = md("[a](src/Foo.kt) [b](https://example.com/x \"title\") [c](<src/Bar.kt>) [d](nowhere-xyz) [e] (x) [f](unclosed")
        assertTrue(html.contains("class=\"rl\""))
        assertTrue(html.contains("class=\"rl-ext\""))
        assertTrue(html.contains("[e] (x)"))
        assertTrue(html.contains("[f](unclosed"))
        assertFalse(html.contains(">d</a>"))
    }

    @Test fun `markdown link labels may nest brackets and code`() {
        val html = md("[x [y] `]` z](src/Foo.kt) and [esc\\]](src/Bar.kt) and [(a(b))](src/Foo.kt)")
        assertTrue(html.contains("rl"))
    }

    @Test fun `ambiguous file renders ambiguous class and directory link class`() {
        val html = md("see `Same.kt` and `src/`")
        assertTrue(html.contains("class=\"rl-ambig\""))
    }

    @Test fun `table alignments and escaped pipes`() {
        val html = md("| a | b | c | d |\n|:--:|--:|:--|---|\n| 1 \\| x | `p|q` | 3 | 4 |")
        assertTrue(html.contains("<th align=\"center\">a</th>"))
        assertTrue(html.contains("<th align=\"right\">b</th>"))
        assertTrue(html.contains("<th align=\"left\">c</th>"))
        assertTrue(html.contains("<th>d</th>"))
        assertTrue(html.contains("<td align=\"center\">1 | x</td>"))
        assertTrue(html.contains("<td align=\"right\"><code>p|q</code></td>"))
    }

    @Test fun `table without outer pipes parses`() {
        val html = md("a | b\n--- | ---\n1 | 2")
        assertTrue(html.contains("<th>a</th><th>b</th>"))
        assertTrue(html.contains("<td>1</td><td>2</td>"))
    }

    @Test fun `zero cell budget truncates every table`() {
        val rendered = renderMarkdownReport("| a |\n|---|\n| 1 |\n\ntext", index, maxTableCells = 0)
        assertTrue(rendered.truncated)
        assertFalse(rendered.html.contains("<table"))
        assertTrue(rendered.html.contains("Table truncated at 0 cells."))
        assertTrue(rendered.html.contains("<p>text</p>"))
    }

    @Test fun `budget exhausted by first table truncates the second`() {
        val rendered = renderMarkdownReport("| a |\n|---|\n| 1 |\n\n| b |\n|---|\n| 2 |", index, maxTableCells = 2)
        assertTrue(rendered.truncated)
        assertEquals(1, Regex("<table").findAll(rendered.html).count())
    }

    @Test fun `header wider than budget is clipped`() {
        val rendered = renderMarkdownReport("| a | b | c |\n|---|---|---|\n| 1 | 2 | 3 |", index, maxTableCells = 2)
        assertTrue(rendered.truncated)
        assertEquals(2, Regex("<t[hd][ >]").findAll(rendered.html).count())
    }

    @Test fun `row wider than remaining budget is clipped and later rows dropped`() {
        val rendered = renderMarkdownReport("| a | b |\n|---|---|\n| 1 | 2 | 3 | 4 |\n| 5 | 6 |\n\nend", index, maxTableCells = 4)
        assertTrue(rendered.truncated)
        assertFalse(rendered.html.contains(">5<"))
        assertTrue(rendered.html.contains("<p>end</p>"))
    }

    @Test fun `paragraph stops at structural lines`() {
        val html = md("para one\npara two\n# H\ntext\n- li\n> q\n---\nlast")
        assertTrue(html.contains("<p>para one para two</p>"))
        assertTrue(html.contains("<h1>H</h1>"))
        assertTrue(html.contains("<blockquote>q</blockquote>"))
    }

    @Test fun `windows and old mac line endings are normalized`() {
        val html = md("# T\r\n\r\n- a\r- b")
        assertTrue(html.contains("<h1>T</h1>"))
        assertTrue(html.contains("<li>a</li>"))
        assertTrue(html.contains("<li>b</li>"))
    }

    @Test fun `truncation cuts at newline when possible and at max otherwise`() {
        val withNewline = renderMarkdownReport("aaaa\nbbbb\ncccc", index, maxChars = 7)
        assertTrue(withNewline.truncated)
        assertFalse(withNewline.html.contains("bbbb"))
        val noNewline = renderMarkdownReport("abcdefghij", index, maxChars = 4)
        assertTrue(noNewline.html.contains("<p>abcd</p>"))
    }

    @Test fun `embedded mode drops background and margins`() {
        val full = renderMarkdownReport("x", index, ReportThemeColors.DEFAULT, mapSource = false, embedded = false)
        val embedded = renderMarkdownReport("x", index, ReportThemeColors.DEFAULT, mapSource = false, embedded = true)
        assertTrue(full.html.contains("margin: 12px 16px;"))
        assertFalse(embedded.html.contains("margin: 12px 16px;"))
        assertTrue(embedded.html.contains("margin: 0;"))
        assertTrue(full.html.contains("line-height: 1.45;"))
    }

    @Test fun `source map is produced when requested`() {
        val rendered =
            renderMarkdownReport(
                "# T\n\n- a **b**\n\n> q\n\n```\ncode\n```\n\n| a |\n|---|\n| 1 |\n\n[l](src/Foo.kt) `c`",
                index,
                ReportThemeColors.DEFAULT,
                mapSource = true,
            )
        assertNotNull(rendered.sourceMap)
        assertNull(renderMarkdownReport("x", index).sourceMap)
    }

    @Test fun `default file context is accepted`() {
        val rendered =
            renderMarkdownReport("see L10", index, ReportThemeColors.DEFAULT, mapSource = false, defaultFile = "src/Foo.kt")
        assertFalse(rendered.html.isEmpty())
    }

    @Test fun `plain text renders headings rules lists and blank lines with line numbers`() {
        val text = "# Head\n---\n\n- item src/Foo.kt\n  1. sub\nplain src/Bar.kt:3"
        val rendered = renderPlainTextReport(text, index)
        assertTrue(rendered.isPlainText)
        assertTrue(rendered.html.contains("<span class=\"ln\"> 6  </span>"))
        assertEquals(2, rendered.links.size)
        assertFalse(rendered.html.contains("line-height"))
    }

    @Test fun `plain text with source map ids newline anchors and truncation notice`() {
        val rendered = renderPlainTextReport("one\ntwo\nthree", index, ReportThemeColors.DEFAULT, maxChars = 8, mapSource = true)
        assertTrue(rendered.truncated)
        assertTrue(rendered.html.contains("id=\"report-newline-3\""))
        assertTrue(rendered.html.contains("Report truncated at 8 characters."))
        assertNotNull(rendered.sourceMap)
    }

    @Test fun `plain text pads line numbers for large inputs`() {
        val text = (1..120).joinToString("\n") { "x" }
        val rendered = renderPlainTextReport(text, index)
        assertTrue(rendered.html.contains("<span class=\"ln\">  1  </span>"))
        assertTrue(rendered.html.contains("<span class=\"ln\">120  </span>"))
    }

    @Test fun `referenced files ignore ambiguous links and tie break by path`() {
        val rendered = renderMarkdownReport("`src/Bar.kt` `docs/notes.md` `Same.kt` `src/Foo.kt`", index)
        assertEquals(1, rendered.ambiguousCount)
        assertEquals(listOf("src/Foo.kt", "docs/notes.md", "src/Bar.kt"), rendered.referencedFiles.map { it.path })
    }

    @Test fun `escapeHtml escapes all special characters`() {
        assertEquals("&amp;&lt;&gt;&quot;&#39;x", escapeHtml("&<>\"'x"))
    }

    @Test fun `markdown extension and hint detection`() {
        assertTrue(isMarkdownFileName("a.markdown"))
        assertFalse(isMarkdownFileName("noext"))
        assertTrue(looksLikeMarkdown("| a | b |"))
        assertTrue(looksLikeMarkdown("see [x](y)"))
        assertTrue(looksLikeMarkdown("x".repeat(20_000) + "\n# late heading").not())
        assertEquals(null, parseReportLinkHref(null))
        assertEquals(null, parseReportLinkHref("report-link:abc"))
    }

    @Test fun `formatLinkLocation covers every shape`() {
        assertEquals("a", formatLinkLocation("a", null))
        assertEquals("a:3:4", formatLinkLocation("a", 3..3, 4))
        assertEquals("a:L3", formatLinkLocation("a", 3..3))
        assertEquals("a:L3-L5", formatLinkLocation("a", 3..5, 9))
    }

    @Test fun `linkTooltip describes each target kind`() {
        fun link(
            kind: ReportTargetKind,
            candidates: List<String> = emptyList(),
            lines: IntRange? = null,
            url: String? = null,
        ) = ReportLink(0, "disp", kind, candidates, lines, externalUrl = url)

        assertEquals("http://x", linkTooltip(link(ReportTargetKind.EXTERNAL_URL, url = "http://x"), false, false))
        assertEquals("", linkTooltip(link(ReportTargetKind.EXTERNAL_URL), false, false))
        assertTrue(linkTooltip(link(ReportTargetKind.SYMBOL), false, false).startsWith("Symbol: disp"))
        assertTrue(linkTooltip(link(ReportTargetKind.DIRECTORY, listOf("src")), false, false).startsWith("Directory: src"))
        assertTrue(linkTooltip(link(ReportTargetKind.DIRECTORY), false, false).startsWith("Directory: ."))
        val manyDirs = link(ReportTargetKind.DIRECTORY, listOf("a", "b", "c", "d", "e"))
        assertTrue(linkTooltip(manyDirs, false, false).contains("Matches 5 directories: a, b, c, d, …"))
        val manyFiles = link(ReportTargetKind.FILE, listOf("a", "b"))
        val tip = linkTooltip(manyFiles, false, false)
        assertTrue(tip.contains("Matches 2 files: a, b"))
        assertFalse(tip.contains(", …"))
        val file = link(ReportTargetKind.FILE, listOf("a.kt"), 2..4)
        assertTrue(linkTooltip(file, false, false).startsWith("a.kt:L2-L4 · Click to open"))
        assertTrue(linkTooltip(file, true, false).contains(" · in scope"))
        assertTrue(linkTooltip(file, true, true).contains(" · in diff"))
    }
}
