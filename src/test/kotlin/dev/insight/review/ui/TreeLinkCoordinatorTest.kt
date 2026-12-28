package dev.insight.review.ui

import dev.insight.review.BriefVersion
import dev.insight.review.TreeBrief
import dev.insight.review.TreeBriefs
import dev.insight.review.TreeConnectionSite
import dev.insight.review.TreeFileConnections
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TreeLinkCoordinatorTest {
    private class FakeDisplay(
        var hidden: Set<String> = emptySet(),
    ) : TreeLinkDisplay {
        var connections: TreeConnectionSelection? = null
        var focus: TreeFocusSelection? = null
        var briefs: TreeBriefs? = null
        var previewHidden = 0

        override fun showConnections(selection: TreeConnectionSelection?) {
            connections = selection
        }

        override fun showFocus(selection: TreeFocusSelection?) {
            focus = selection
        }

        override fun showBriefs(briefs: TreeBriefs?) {
            this.briefs = briefs
        }

        override fun drawn(path: String) = path !in hidden

        override fun hideConnectionPreview() {
            previewHidden++
        }
    }

    private class FakeWriter(
        val gate: CompletableDeferred<Unit>? = null,
        override val version: BriefVersion = BriefVersion.DEFAULT,
        val text: String? = null,
    ) : TreeLinkWriter {
        val links = mutableListOf<Pair<String, String>>()

        override suspend fun link(
            from: String,
            to: String,
            site: TreeConnectionSite,
        ): String {
            links += from to to
            gate?.await()
            return text ?: "$from uses $to"
        }

        override suspend fun occurrence(
            from: String,
            to: String,
            site: TreeConnectionSite,
            index: Int,
        ) = "occurrence $index"
    }

    private val apiSite = TreeConnectionSite(1, 2)
    private val storeSite = TreeConnectionSite(3, 4)
    private val hiddenSite = TreeConnectionSite(5, 6)
    private val graph =
        mapOf(
            "src/App.kt" to
                TreeFileConnections(
                    incoming = mapOf("src/Main.kt" to apiSite),
                    outgoing = mapOf("src/Store.kt" to storeSite, "test/AppTest.kt" to hiddenSite),
                ),
            "src/Main.kt" to TreeFileConnections(incoming = emptyMap(), outgoing = mapOf("src/App.kt" to apiSite)),
            "src/Store.kt" to TreeFileConnections(incoming = mapOf("src/App.kt" to storeSite), outgoing = emptyMap()),
        )
    private val links: TreeLinks = { graph }

    private fun test(block: suspend CoroutineScope.(CoroutineScope) -> Unit) =
        runBlockingWithTimeout {
            val scope = CoroutineScope(coroutineContext + Job())
            try {
                block(scope)
            } finally {
                scope.cancel()
            }
        }

    /** Lets the launched work run on the single test thread. */
    private suspend fun settle() = repeat(20) { yield() }

    @Test fun `toggling a file shows its links, toggling again hides them`() =
        test { scope ->
            val display = FakeDisplay()
            val coordinator = TreeLinkCoordinator(scope, display)
            coordinator.toggleConnections(links, "src/App.kt")
            assertEquals("Resolving code connections…", display.connections?.message)
            settle()
            assertEquals(graph["src/App.kt"], display.connections?.connections)
            coordinator.toggleConnections(links, "src/App.kt")
            assertNull(display.connections)
            assertNull(coordinator.connectionSelection)
        }

    @Test fun `a file without live source says so, and a failing resolution points to the log`() =
        test { scope ->
            val display = FakeDisplay()
            val coordinator = TreeLinkCoordinator(scope, display)
            coordinator.toggleConnections(links, "README.md")
            settle()
            assertEquals(TreeConnectionSelection("README.md", message = "No live source available"), display.connections)
            coordinator.toggleConnections({ error("index failed") }, "src/App.kt")
            settle()
            assertEquals("Could not resolve code connections. See the IDE log.", display.connections?.message)
        }

    @Test fun `briefs cover the file and its drawn links, and toggling again hides them but keeps the links`() =
        test { scope ->
            val display = FakeDisplay(hidden = setOf("test/AppTest.kt"))
            val writer = FakeWriter()
            val coordinator = TreeLinkCoordinator(scope, display, { writer }, fileBrief = { "brief of $it" })
            coordinator.toggleBriefs(links, "src/App.kt")
            assertEquals(TreeBriefs.pending("src/App.kt"), display.briefs)
            settle()
            val briefs = display.briefs!!
            assertEquals(TreeBrief.Ready("brief of src/App.kt"), briefs.file)
            assertEquals(mapOf("src/Main.kt" to TreeBrief.Ready("src/Main.kt uses src/App.kt")), briefs.incoming)
            assertEquals(mapOf("src/Store.kt" to TreeBrief.Ready("src/App.kt uses src/Store.kt")), briefs.outgoing)
            assertFalse(("src/App.kt" to "test/AppTest.kt") in writer.links)
            assertEquals("src/Main.kt uses src/App.kt", apiSite.brief)

            coordinator.toggleBriefs(links, "src/App.kt")
            assertNull(display.briefs)
            assertEquals(graph["src/App.kt"], display.connections?.connections)
        }

    @Test fun `showing another file's links cancels and drops the briefs`() =
        test { scope ->
            val display = FakeDisplay()
            val gate = CompletableDeferred<Unit>()
            val writer = FakeWriter(gate)
            val coordinator = TreeLinkCoordinator(scope, display, { writer }, fileBrief = { "brief" })
            coordinator.toggleBriefs(links, "src/App.kt")
            settle()
            assertTrue(display.briefs!!.running)
            coordinator.toggleConnections(links, "src/Store.kt")
            assertNull(display.briefs)
            gate.complete(Unit)
            settle()
            assertNull(display.briefs)
            assertNull(apiSite.brief)
            assertEquals(graph["src/Store.kt"], display.connections?.connections)
        }

    @Test fun `the Tree and a link window asking for one link at once share a single request`() =
        test { scope ->
            val display = FakeDisplay()
            val gate = CompletableDeferred<Unit>()
            val writer = FakeWriter(gate)
            val coordinator = TreeLinkCoordinator(scope, display, { writer }, fileBrief = { null })
            coordinator.toggleBriefs(links, "src/App.kt")
            settle()
            val window = coordinator.connectionBriefing()!!.begin()
            val fromWindow = scope.async { window.link("src/Main.kt", "src/App.kt", apiSite) }
            settle()
            gate.complete(Unit)
            assertEquals("src/Main.kt uses src/App.kt", fromWindow.await())
            settle()
            assertEquals(1, writer.links.count { it == "src/Main.kt" to "src/App.kt" })
            assertEquals(TreeBrief.Ready("src/Main.kt uses src/App.kt"), display.briefs?.incoming?.get("src/Main.kt"))
        }

    @Test fun `a link brief written in a link window appears beside the shown links`() =
        test { scope ->
            val display = FakeDisplay()
            val writer = FakeWriter()
            val coordinator = TreeLinkCoordinator(scope, display, { writer })
            coordinator.toggleConnections(links, "src/Store.kt")
            settle()
            val request = coordinator.connectionBriefing()!!.begin()
            assertEquals("src/App.kt uses src/Store.kt", request.link("src/App.kt", "src/Store.kt", storeSite))
            assertEquals(
                TreeBriefs(
                    "src/Store.kt",
                    file = null,
                    incoming =
                        mapOf(
                            "src/App.kt" to TreeBrief.Ready("src/App.kt uses src/Store.kt"),
                        ),
                ),
                display.briefs,
            )
            assertEquals("occurrence 1", request.occurrence("src/App.kt", "src/Store.kt", storeSite, 1))
            assertEquals("occurrence 1", storeSite.occurrenceBriefs[1])
        }

    @Test fun `edited prompts write the stored briefs again`() =
        test { scope ->
            var writer = FakeWriter()
            val coordinator = TreeLinkCoordinator(scope, FakeDisplay(), { writer })

            suspend fun brief() {
                val window = coordinator.connectionBriefing()!!.begin()
                window.prepare(storeSite)
                assertEquals("src/App.kt uses src/Store.kt", window.link("src/App.kt", "src/Store.kt", storeSite))
                window.occurrence("src/App.kt", "src/Store.kt", storeSite, 1)
            }
            brief()
            brief()
            assertEquals(1, writer.links.size)
            writer = FakeWriter(version = BriefVersion(link = "edited", occurrence = ""))
            val window = coordinator.connectionBriefing()!!.begin()
            window.prepare(storeSite)
            assertNull(storeSite.brief)
            assertEquals("The occurrence prompt did not change", "occurrence 1", storeSite.occurrenceBriefs[1])
            brief()
            brief()
            assertEquals(1, writer.links.size)
        }

    @Test fun `a late brief from edited prompts cannot replace the current row brief`() =
        test { scope ->
            val gate = CompletableDeferred<Unit>()
            var writer = FakeWriter(gate, text = "Old description")
            val display = FakeDisplay()
            val coordinator = TreeLinkCoordinator(scope, display, { writer })
            coordinator.toggleConnections(links, "src/Store.kt")
            settle()
            val briefing = checkNotNull(coordinator.connectionBriefing { writer.version })

            suspend fun brief() {
                val window = briefing.begin()
                window.prepare(storeSite)
                window.link("src/App.kt", "src/Store.kt", storeSite)
            }

            val old = scope.async { brief() }
            settle()
            writer = FakeWriter(version = BriefVersion(link = "edited", occurrence = ""), text = "Current description")
            brief()
            gate.complete(Unit)
            old.await()

            assertEquals("Current description", storeSite.brief)
            assertEquals(TreeBrief.Ready("Current description"), display.briefs?.incoming?.get("src/App.kt"))
        }

    @Test fun `without a writer there are no briefs`() =
        test { scope ->
            val display = FakeDisplay()
            val coordinator = TreeLinkCoordinator(scope, display)
            assertFalse(coordinator.canBrief)
            assertNull(coordinator.connectionBriefing())
            coordinator.toggleBriefs(links, "src/App.kt")
            assertNull(display.briefs)
            assertNull(display.connections)
        }

    @Test fun `focus resolves the linked files and the same path leaves it`() =
        test { scope ->
            val display = FakeDisplay()
            val coordinator = TreeLinkCoordinator(scope, display)
            coordinator.toggleFocus(links, "src", directory = true, files = listOf("src/Store.kt"))
            assertEquals("Resolving linked files…", display.focus?.message)
            settle()
            assertEquals(setOf("src/Store.kt", "src/App.kt"), display.focus?.links?.visibleFiles)
            coordinator.toggleFocus(links, "src", directory = true, files = listOf("src/Store.kt"))
            assertNull(display.focus)
            coordinator.toggleFocus(links, "docs", directory = true, files = listOf("docs/readme.md"))
            settle()
            assertEquals("No live source available", display.focus?.message)
            coordinator.clearFocus()
            assertNull(coordinator.focusSelection)
        }

    @Test fun `reset cancels running work and forgets every selection`() =
        test { scope ->
            val display = FakeDisplay()
            val gate = CompletableDeferred<Unit>()
            val coordinator = TreeLinkCoordinator(scope, display, { FakeWriter(gate) }, fileBrief = { "brief" })
            coordinator.toggleBriefs(links, "src/App.kt")
            coordinator.toggleFocus(links, "src/App.kt", directory = false, files = listOf("src/App.kt"))
            settle()
            coordinator.reset()
            assertNull(coordinator.connectionSelection)
            assertNull(coordinator.focusSelection)
            assertNull(coordinator.briefs)
            assertEquals(1, display.previewHidden)
            gate.complete(Unit)
            settle()
            assertNull(coordinator.briefs)
            assertNull(storeSite.brief)
        }
}
