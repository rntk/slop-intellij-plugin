package dev.insight.codereview

import dev.insight.knowledge.ExcludedClaim
import dev.insight.knowledge.ExclusionReason
import dev.insight.knowledge.RenderedDoc
import dev.insight.knowledge.ui.KnowledgeReport
import dev.insight.knowledge.ui.ReportKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeKnowledgeTextTest {
    private fun doc(
        markdown: String = "# Flow\n\nText.\n\n",
        excluded: List<ExcludedClaim> = emptyList(),
        warnings: List<String> = emptyList(),
    ) = RenderedDoc("flows/flow.md", markdown, listOf("c-1"), emptyList(), excluded, warnings)

    private fun report(
        kind: ReportKind,
        title: String = kind.name,
    ) = KnowledgeReport(kind, title, "# $title")

    @Test fun `docs label is the flows glob without a choice`() {
        assertEquals("flows/*.md", docsLabel(0))
    }

    @Test fun `docs label counts one chosen doc in the singular`() {
        assertEquals("1 chosen doc", docsLabel(1))
    }

    @Test fun `docs label counts several chosen docs in the plural`() {
        assertEquals("2 chosen docs", docsLabel(2))
    }

    @Test fun `check status pluralizes the docs`() {
        assertEquals("Checked 5 statements in 1 doc: 2 to look at, 3 ok.", checkStatus(5, 1, 2, 3))
        assertEquals("Checked 0 statements in 0 docs: 0 to look at, 0 ok.", checkStatus(0, 0, 0, 0))
        assertEquals("Checked 9 statements in 4 docs: 1 to look at, 8 ok.", checkStatus(9, 4, 1, 8))
    }

    @Test fun `fixed statuses and the distill and render statuses read as before`() {
        assertEquals("No docs to check. Add Markdown files under flows/ or choose docs.", NO_DOCS_STATUS)
        assertEquals("There are no files in scope to distill.", NO_SCOPE_STATUS)
        assertEquals(
            "No assistant is configured (no key). Set up a model in Settings, then distill the scope.",
            noAssistantStatus("no key"),
        )
        assertEquals(
            "No assistant is configured (null). Set up a model in Settings, then distill the scope.",
            noAssistantStatus(null),
        )
        assertEquals("Distilled 3 of 4 areas (1 unchanged): 7 ops, 2 rejected by the ratchet.", distillStatus(3, 4, 1, 7, 2))
        assertEquals("Rendered a draft of flows/a.md from 6 claims; nothing was written.", renderStatus("flows/a.md", 6))
    }

    @Test fun `new reports replace those of the same kind`() {
        val old = listOf(report(ReportKind.DRIFT, "old drift"), report(ReportKind.DRAFT, "old draft"))
        val merged = mergeReports(old, listOf(report(ReportKind.DRIFT, "new drift")))
        assertEquals(listOf("new drift", "old draft"), merged.map { it.title })
    }

    @Test fun `merged reports are ordered by kind`() {
        val old = listOf(report(ReportKind.DIFF, "diff"))
        val merged = mergeReports(old, listOf(report(ReportKind.DRAFT, "draft"), report(ReportKind.DRIFT, "drift")))
        assertEquals(listOf(ReportKind.DRIFT, ReportKind.DRAFT, ReportKind.DIFF), merged.map { it.kind })
    }

    @Test fun `merging nothing keeps the reports and merging into nothing adds them`() {
        val old = listOf(report(ReportKind.DRAFT), report(ReportKind.DIFF))
        assertEquals(old, mergeReports(old, emptyList()))
        assertEquals(old, mergeReports(emptyList(), old))
        assertEquals(emptyList<KnowledgeReport>(), mergeReports(emptyList(), emptyList()))
    }

    @Test fun `the activity log keeps lines oldest first`() {
        val log = ActivityLog()
        log.add("a")
        log.add("b")
        assertEquals(listOf("a", "b"), log.snapshot())
    }

    @Test fun `the activity log drops the oldest line past its cap`() {
        val log = ActivityLog(max = 3)
        (1..5).forEach { log.add("line $it") }
        assertEquals(listOf("line 3", "line 4", "line 5"), log.snapshot())
    }

    @Test fun `the activity log is capped at 400 lines by default`() {
        val log = ActivityLog()
        repeat(MAX_ACTIVITY + 10) { log.add("line $it") }
        val lines = log.snapshot()
        assertEquals(400, lines.size)
        assertEquals("line 10", lines.first())
        assertEquals("line 409", lines.last())
    }

    @Test fun `a snapshot does not follow later lines and clear empties the log`() {
        val log = ActivityLog()
        log.add("a")
        val before = log.snapshot()
        log.add("b")
        assertEquals(listOf("a"), before)
        log.clear()
        assertEquals(emptyList<String>(), log.snapshot())
    }

    @Test fun `a draft of an existing doc has a note, the text and nothing else`() {
        assertEquals(
            "> Draft for `flows/flow.md`. Nothing was written to disk; use Copy draft to take it.\n\n# Flow\n\nText.\n",
            draftMarkdown(doc(), exists = true),
        )
    }

    @Test fun `a draft of a new doc says so`() {
        val text = draftMarkdown(doc(), exists = false)
        assertTrue(text.startsWith("> Draft for `flows/flow.md` (a new doc). Nothing was written to disk; use Copy draft to take it.\n"))
    }

    @Test fun `a draft counts what it left out by reason`() {
        val excluded =
            listOf(
                ExcludedClaim("c-2", ExclusionReason.OVER_LIMIT),
                ExcludedClaim("c-3", ExclusionReason.SUSPECT),
                ExcludedClaim("c-4", ExclusionReason.OVER_LIMIT),
            )
        val text = draftMarkdown(doc(excluded = excluded), exists = true)
        assertTrue(text.contains("Text.\n\n---\n\nLeft out of the draft: 2 over limit, 1 suspect.\n"))
        assertFalse(text.contains("Warnings:"))
    }

    @Test fun `a draft lists warnings`() {
        val text = draftMarkdown(doc(warnings = listOf("one", "two")), exists = true)
        assertTrue(text.endsWith("Text.\n\nWarnings:\n- one\n- two\n"))
        assertFalse(text.contains("Left out"))
    }

    @Test fun `a draft with exclusions and warnings shows both in order`() {
        val text =
            draftMarkdown(doc(excluded = listOf(ExcludedClaim("c-2", ExclusionReason.DETAIL)), warnings = listOf("w")), exists = true)
        assertTrue(text.endsWith("---\n\nLeft out of the draft: 1 detail.\n\nWarnings:\n- w\n"))
    }

    @Test fun `a blank diff says the draft matches`() {
        assertEquals("# Diff for flows/a.md\n\nThe draft matches the existing doc.\n", diffMarkdown("flows/a.md", " \n", exists = true))
        assertEquals("# Diff for flows/a.md\n\nThe draft matches the existing doc.\n", diffMarkdown("flows/a.md", "", exists = false))
    }

    @Test fun `a diff of an existing doc is a proposal to change it`() {
        assertEquals(
            "# Diff for flows/a.md\n\n" +
                "What the draft would change in the existing doc. A proposal: the doc is not written.\n\n" +
                "```diff\n-a\n+b\n```\n",
            diffMarkdown("flows/a.md", "-a\n+b\n", exists = true),
        )
    }

    @Test fun `a diff of a new doc is a proposal to add it`() {
        assertEquals(
            "# Diff for flows/a.md\n\n" +
                "The doc does not exist yet; this is what the draft would add. A proposal: nothing is written.\n\n" +
                "```diff\n+b\n```\n",
            diffMarkdown("flows/a.md", "+b\n", exists = false),
        )
    }

    @Test fun `a diff containing a fence is fenced longer`() {
        val text = diffMarkdown("flows/a.md", "+```\n", exists = true)
        assertTrue(text.contains("````diff\n+```\n````\n"))
    }
}
