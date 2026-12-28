package dev.insight.review.ui

import dev.insight.linkedtext.ProjectReportSnapshot
import dev.insight.linkedtext.ReportIndexedEntry
import dev.insight.linkedtext.ReportProjectIndex
import dev.insight.linkedtext.ReportThemeColors
import dev.insight.links.SymbolNames
import dev.insight.model.ReviewSource
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportLoaderTest {
    private class FakeAccess : ReportSourceAccess {
        override var hasProject = true
        val texts = mutableMapOf<String, CompletableDeferred<String>>()
        var indexed: () -> List<String> = { listOf("src/A.kt") }
        var names: suspend () -> SymbolNames = { SymbolNames.NONE }
        val freshRequests = mutableListOf<Boolean>()
        var reads = 0

        override suspend fun snapshot(
            reviewFiles: List<ReviewSource>,
            reportFileDir: String?,
            fresh: Boolean,
        ): ProjectReportSnapshot {
            freshRequests += fresh
            val files = indexed()
            return ProjectReportSnapshot(
                ReportProjectIndex(fileEntries = files.map { ReportIndexedEntry(it, null) }, reportFileDir = reportFileDir),
                listOf("docs/a.md"),
            )
        }

        override suspend fun symbolNames() = names()

        override suspend fun read(
            source: ReportSource,
            absolutePath: String?,
        ): LoadedReport {
            reads++
            return LoadedReport(null, texts.getValue(source.label).await())
        }
    }

    private val view = ReportViewerState()
    private val access = FakeAccess()
    private var failures = 0
    private var changes = 0
    private var renderColors: () -> ReportThemeColors = { ReportThemeColors.DEFAULT }

    private fun test(block: suspend (ReportLoader) -> Unit) =
        runBlockingWithTimeout {
            val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
            val loader =
                ReportLoader(view, access, { scope }, { renderColors() }, failed = { failures++ }, changed = { changes++ })
            try {
                block(loader)
            } finally {
                loader.dispose()
                scope.cancel()
            }
        }

    private suspend fun until(condition: () -> Boolean) {
        while (!condition()) delay(5)
    }

    private fun text(path: String) = access.texts.getOrPut(path) { CompletableDeferred() }

    private fun ReportLoader.open(path: String) {
        view.source = ReportSource.ProjectFile(path)
        view.rendered = null
        view.rawContent = null
        view.rawContentSource = null
        load()
    }

    private fun shown() = !view.loading && view.rendered != null

    private fun card(revision: Int = 0) = ReportViewerCard(emptyList(), null, revision)

    @Test fun `a report replaced while it is read never shows`() =
        test { loader ->
            loader.prepare(card())
            loader.open("docs/a.md")
            until { access.reads == 1 }
            loader.open("docs/b.md")
            text("docs/a.md").complete("Old")
            text("docs/b.md").complete("New")
            until(::shown)

            assertEquals("New", view.rawContent)
            assertSame(view.source, view.rawContentSource)
            assertTrue("New" in view.rendered!!.html)
        }

    @Test fun `a source changed without a new load drops the text read for the old one`() =
        test { loader ->
            loader.prepare(card())
            loader.open("docs/a.md")
            until { access.reads == 1 }
            view.source = ReportSource.ProjectFile("docs/b.md")
            text("docs/a.md").complete("Old")
            delay(50)

            assertNull(view.rawContent)
            assertNull(view.rendered)
        }

    @Test fun `a failed read leaves its message and no report`() =
        test { loader ->
            loader.prepare(card())
            text("docs/a.md").completeExceptionally(IllegalStateException("Cannot read docs/a.md"))
            loader.open("docs/a.md")
            until { failures == 1 }

            assertEquals("Cannot read docs/a.md", view.errorMessage)
            assertFalse(view.loading)
            assertNull(view.rendered)
        }

    @Test fun `a failed rendering ends loading, and a later one clears its message`() =
        test { loader ->
            loader.prepare(card())
            text("docs/a.md").complete("Body")
            loader.open("docs/a.md")
            until(::shown)

            renderColors = { error("Cannot render docs/a.md") }
            loader.showAgain()
            until { failures == 1 }
            assertEquals("Cannot render docs/a.md", view.errorMessage)
            assertFalse(view.loading)
            assertNull(view.rendered)
            assertEquals("Body", view.rawContent)

            renderColors = { ReportThemeColors.DEFAULT }
            loader.showAgain()
            assertNull(view.errorMessage)
            until(::shown)
            assertNull(view.errorMessage)
            assertEquals(1, access.reads)
        }

    @Test fun `a failed load cannot clear the text of a replacement render of the same source`() =
        test { loader ->
            loader.prepare(card())
            text("docs/a.md").complete("Body")
            renderColors = {
                renderColors = { ReportThemeColors.DEFAULT }
                loader.showAgain()
                error("Obsolete render")
            }
            loader.open("docs/a.md")
            until(::shown)

            assertEquals(0, failures)
            assertNull(view.errorMessage)
            assertEquals("Body", view.rawContent)
            assertEquals(1, access.reads)
        }

    @Test fun `a failed render cannot publish an error after the page closes`() =
        test { loader ->
            loader.prepare(card())
            text("docs/a.md").complete("Body")
            loader.open("docs/a.md")
            until(::shown)

            var released = false
            renderColors = {
                loader.release()
                released = true
                error("Render after release")
            }
            loader.showAgain()
            until { released }

            assertEquals(0, failures)
            assertNull(view.errorMessage)
            assertNull(view.rendered)
            assertFalse(view.loading)
        }

    @Test fun `a new revision indexes again and links the shown report to it`() =
        test { loader ->
            access.indexed = { listOf("src/Old.kt") }
            loader.prepare(card())
            text("docs/a.md").complete("See src/New.kt")
            loader.open("docs/a.md")
            until(::shown)
            assertTrue(view.rendered!!.links.isEmpty())

            access.indexed = { listOf("src/New.kt") }
            loader.contentChanged(card(revision = 1))
            until { shown() && view.rendered!!.links.isNotEmpty() }

            assertEquals(
                "src/New.kt",
                view.rendered!!
                    .links
                    .single()
                    .primaryPath,
            )
            assertTrue(access.freshRequests.last())
            assertEquals(1, access.reads)
        }

    @Test fun `symbol names that arrive later render the report again`() =
        test { loader ->
            val names = CompletableDeferred<SymbolNames>()
            access.names = { names.await() }
            loader.prepare(card())
            text("docs/a.md").complete("Calls `Widget.build` here")
            loader.open("docs/a.md")
            until(::shown)
            assertTrue(view.rendered!!.links.isEmpty())

            names.complete(SymbolNames.of(listOf("Widget", "build")))
            until { shown() && view.rendered!!.links.isNotEmpty() }
        }

    @Test fun `closing the page drops a file's text and reopening reads it again`() =
        test { loader ->
            loader.prepare(card())
            text("docs/a.md").complete("Body")
            loader.open("docs/a.md")
            until(::shown)

            loader.release()
            assertNull(view.rendered)
            assertNull(view.rawContent)
            assertNull(loader.index)
            assertNull(loader.content)
            assertNotNull(view.source)

            loader.prepare(card())
            until(::shown)
            assertEquals(2, access.reads)
            assertEquals("Body", view.rawContent)
        }

    @Test fun `closing the page keeps pasted text, which renders once the index is ready`() =
        test { loader ->
            val pasted = ReportSource.PastedText("Notes", "Body")
            loader.prepare(card())
            view.source = pasted
            view.rawContent = pasted.text
            view.rawContentSource = pasted
            loader.show(pasted.text)
            until(::shown)

            loader.release()
            assertEquals("Body", view.rawContent)
            loader.prepare(card())
            until(::shown)
            assertEquals(0, access.reads)
        }

    @Test fun `closing the page stops a report still being read`() =
        test { loader ->
            loader.prepare(card())
            loader.open("docs/a.md")
            until { access.reads == 1 }
            loader.release()
            text("docs/a.md").complete("Late")
            delay(50)

            assertFalse(view.loading)
            assertNull(view.rawContent)
            assertNull(view.rendered)
        }

    @Test fun `without a project links resolve against the review's files`() =
        test { loader ->
            access.hasProject = false
            loader.prepare(card(revision = 4))

            assertTrue(view.indexLoaded)
            assertNotNull(loader.index)
            assertTrue(access.freshRequests.isEmpty())
        }

    @Test fun `a disposed loader starts nothing`() =
        test { loader ->
            loader.dispose()
            loader.open("docs/a.md")
            loader.show("Text")
            delay(20)

            assertEquals(0, access.reads)
            assertFalse(view.loading)
            assertEquals(0, changes)
        }
}
