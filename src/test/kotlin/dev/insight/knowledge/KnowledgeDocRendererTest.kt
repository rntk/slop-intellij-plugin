package dev.insight.knowledge

import com.intellij.openapi.diagnostic.ControlFlowException
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.testing.runBlockingWithTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class KnowledgeDocRendererTest {
    private fun claim(
        id: String,
        text: String = "Claim $id holds",
        level: ClaimLevel = ClaimLevel.MODULE,
        area: String = "src/app",
        anchors: List<Anchor> = emptyList(),
        citations: List<Citation> = emptyList(),
        tags: Set<String> = emptySet(),
        stability: Double? = null,
        status: ClaimStatus = ClaimStatus.Live,
    ) = Claim(id, text, level, ClaimOrigin.GENERATED, area, anchors, citations, tags, stability, status)

    private fun state(vararg claims: Claim) = KnowledgeState(claims.associateBy { it.id })

    private fun renderer(
        complete: CompletionFn? = null,
        limits: DocRenderLimits = DocRenderLimits(),
    ) = KnowledgeDocRenderer(complete, ClaimClassifier(null), limits)

    private fun reply(content: String): CompletionFn = { Completion(content) }

    @Test fun `deterministic doc cites every selected claim and excludes unsuitable ones`() =
        runBlockingWithTimeout {
            val doc =
                renderer().render(
                    state(
                        claim("c-1", "The app wires its services at startup", ClaimLevel.FLOW),
                        claim("c-2", "Requests retry up to 3 times", ClaimLevel.MODULE),
                        claim("c-3", "A helper", tags = setOf("detail")),
                        claim("c-4", "Maybe stale", status = ClaimStatus.Suspect("drift")),
                        claim("c-5", "Elsewhere", area = "lib"),
                        claim("c-6", "Below the area", area = "src/app/sub"),
                        claim("c-7", "Gone", status = ClaimStatus.Retired("old", RetireEvidence.ByUser("x"))),
                    ),
                    DocTarget("App", "/src/app/"),
                )
            assertEquals("flows/app.md", doc.path)
            assertEquals(listOf("c-1", "c-6"), doc.usedClaimIds)
            assertTrue(doc.unplaced.isEmpty())
            assertEquals(
                setOf(
                    ExcludedClaim("c-4", ExclusionReason.SUSPECT),
                    ExcludedClaim("c-2", ExclusionReason.VOLATILE),
                    ExcludedClaim("c-3", ExclusionReason.DETAIL),
                ),
                doc.excluded.toSet(),
            )
            assertEquals("# App flow", doc.markdown.lines().first())
            assertTrue(doc.markdown, "The app wires its services at startup. <!-- c-1 -->" in doc.markdown)
            assertTrue(doc.markdown, "Below the area. <!-- c-6 -->" in doc.markdown)
            assertTrue(doc.warnings.isEmpty())
        }

    @Test fun `claims beyond the limit are excluded and surplus groups merge into the last paragraph`() =
        runBlockingWithTimeout {
            val claims =
                listOf(
                    claim("a", "Alpha", ClaimLevel.FLOW, area = "x"),
                    claim("b", "Beta", ClaimLevel.MODULE, area = "y"),
                    claim("c", "Gamma", ClaimLevel.MODULE, area = "z", stability = 0.9),
                    claim("d", "Delta", ClaimLevel.MODULE, area = "z", stability = 0.1),
                )
            val doc =
                renderer(limits = DocRenderLimits(maxClaims = 3, maxParagraphs = 2, embedCitations = false)).render(
                    state(*claims.toTypedArray()),
                    DocTarget("Everything flow", ""),
                )
            assertEquals(listOf(ExcludedClaim("d", ExclusionReason.OVER_LIMIT)), doc.excluded)
            assertEquals(
                """
                # Everything flow

                Alpha.

                Beta. Gamma.

                """.trimIndent(),
                doc.markdown,
            )
        }

    @Test fun `an empty selection warns and renders only the heading`() =
        runBlockingWithTimeout {
            var called = false
            val doc =
                renderer({
                    called = true
                    Completion("{}")
                }).render(KnowledgeState.EMPTY, DocTarget("Empty", "src", "docs/x.md"))
            assertFalse(called)
            assertEquals("docs/x.md", doc.path)
            assertEquals(listOf("No claims selected for 'Empty'"), doc.warnings)
            assertEquals("# Empty flow\n", doc.markdown)
        }

    @Test fun `entry points rank paths by votes and link relative to the doc`() =
        runBlockingWithTimeout {
            val doc =
                renderer(limits = DocRenderLimits(entryPoints = 3)).render(
                    state(
                        claim(
                            "c-1",
                            anchors =
                                listOf(
                                    Anchor(AnchorKind.DIRECTORY, "./src/app/"),
                                    Anchor(AnchorKind.FILE, "src/app/Main.kt"),
                                    Anchor(AnchorKind.SYMBOL, "app.Main"),
                                    Anchor(AnchorKind.FILE, "../outside.kt"),
                                    Anchor(AnchorKind.FILE, "/abs.kt"),
                                    Anchor(AnchorKind.DIRECTORY, "https://example.com/x"),
                                ),
                        ),
                        claim("c-2", citations = listOf(Citation("src/app/Main.kt", 1, 2), Citation(" "))),
                        claim("c-3", anchors = listOf(Anchor(AnchorKind.DIRECTORY, "src/app"))),
                    ),
                    DocTarget("App", "src"),
                )
            val section = doc.markdown.substringAfter("Entry points for further exploration:\n\n")
            assertEquals("- [Main.kt](../src/app/Main.kt)\n- [app/](../src/app)\n", section)
        }

    @Test fun `entry points can be turned off`() =
        runBlockingWithTimeout {
            val doc =
                renderer(limits = DocRenderLimits(entryPoints = 0)).render(
                    state(claim("c-1", anchors = listOf(Anchor(AnchorKind.FILE, "src/app/Main.kt")))),
                    DocTarget("App", "src"),
                )
            assertFalse(doc.markdown.contains("Entry points"))
        }

    @Test fun `model wording is used with entry point descriptions and unplaced claims are listed`() =
        runBlockingWithTimeout {
            var prompt = ""
            val complete: CompletionFn = { request ->
                prompt = request.messages.last().content
                Completion(
                    """{"paragraphs":[{"text":"The app starts.","claimIds":["c-1"]}],
                       "entryPoints":[{"path":"src/app/Main.kt","description":"Starts the app."}]}""",
                )
            }
            val doc =
                renderer(complete).render(
                    state(
                        claim("c-1", "Starts   the app", anchors = listOf(Anchor(AnchorKind.FILE, "src/app/Main.kt"))),
                        claim("c-2", "Second\nfact"),
                    ),
                    DocTarget("App", "src"),
                )
            assertTrue(prompt, "- [c-2] Second fact" in prompt)
            assertTrue(prompt, "Candidate entry points:\n- src/app/Main.kt" in prompt)
            assertEquals(listOf("c-1"), doc.usedClaimIds)
            assertEquals(listOf("c-2"), doc.unplaced)
            assertTrue(doc.markdown, "The app starts. <!-- c-1 -->" in doc.markdown)
            assertTrue(doc.markdown, "- [Main.kt](../src/app/Main.kt) — Starts the app" in doc.markdown)
            assertTrue(doc.markdown, doc.markdown.endsWith("## Not placed\n\n- Second fact\n"))
        }

    @Test fun `too many model paragraphs are cut with a warning`() =
        runBlockingWithTimeout {
            val doc =
                renderer(
                    reply("""{"paragraphs":[{"text":"One","claimIds":["c-1"]},{"text":"Two","claimIds":["c-2"]}]}"""),
                    DocRenderLimits(maxParagraphs = 1),
                ).render(state(claim("c-1"), claim("c-2")), DocTarget("App", "src"))
            assertEquals(listOf("Dropped paragraphs beyond the limit of 1"), doc.warnings)
            assertEquals(listOf("c-1"), doc.usedClaimIds)
            assertEquals(listOf("c-2"), doc.unplaced)
        }

    @Test fun `unusable or failing model replies fall back to deterministic rendering`() =
        runBlockingWithTimeout {
            val target = DocTarget("App", "src")
            val claims = state(claim("c-1", "Fact one"))

            val empty = renderer(reply("""{"paragraphs":[]}""")).render(claims, target)
            assertEquals(listOf("Model returned no usable paragraphs; used deterministic rendering"), empty.warnings)
            assertTrue("Fact one. <!-- c-1 -->" in empty.markdown)

            val failed = renderer({ throw IOException("offline") }).render(claims, target)
            assertEquals(listOf("Model call failed (offline); used deterministic rendering"), failed.warnings)
            assertEquals(listOf("c-1"), failed.usedClaimIds)
        }

    @Test fun `IDE control flow escapes the model call`() =
        runBlockingWithTimeout {
            val stop = object : RuntimeException(), ControlFlowException {}
            val error = runCatching { renderer({ throw stop }).render(state(claim("c-1")), DocTarget("App", "src")) }.exceptionOrNull()
            assertSame(stop, error)
        }

    @Test fun `doc targets slug their titles`() {
        assertEquals("flows/call-graph-ui.md", DocTarget("  Call Graph / UI! ", "").docPath)
        assertEquals("knowledge", DocTarget.slug("???"))
        assertEquals("docs/a.md", DocTarget("A", setOf("x"), "docs/a.md").docPath)
    }

    @Test fun `relative links walk up from the doc directory`() {
        assertEquals("../src/Main.kt", KnowledgeDocRenderer.relativeLink("flows/app.md", "src/Main.kt"))
        assertEquals("Main.kt", KnowledgeDocRenderer.relativeLink("src/doc.md", "src/Main.kt"))
        assertEquals("src/Main.kt", KnowledgeDocRenderer.relativeLink("README.md", "/src/Main.kt"))
        assertEquals("../../a/b", KnowledgeDocRenderer.relativeLink("docs/x/doc.md", "a/b"))
    }
}
