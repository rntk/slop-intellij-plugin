package dev.insight.diff

import dev.insight.model.ReviewFile
import dev.insight.model.SourceChunk
import dev.insight.model.SummaryKind
import dev.insight.review.ReviewSummaries
import dev.insight.review.Summary
import dev.insight.review.SummaryNode
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource
import dev.insight.review.buildSummaryTree
import dev.insight.review.ui.ChangeSummariesViewState
import dev.insight.review.ui.SummaryLinkNode
import dev.insight.review.ui.directory
import dev.insight.review.ui.fullSummary
import dev.insight.review.ui.pathKeys
import dev.insight.review.ui.summaryLinkTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SummaryLinkTreeTest {
    private val files = listOf("a.kt", "b.kt").map { ReviewFile(it, "/repo/$it", null, "modified", "-old\n+new\n", "1") }
    private val tree = buildSummaryTree(files)

    private fun summaries(root: Summary) =
        ReviewSummaries(
            tree,
            tree.nodes.associate { node ->
                node.id to
                    if (node.id == 0) {
                        root
                    } else {
                        Summary(
                            listOf(
                                SummarySegment("First behavior", listOf(SummarySource.Rows(1, 1))),
                                SummarySegment("Second behavior", listOf(SummarySource.Rows(2, 2))),
                            ),
                        )
                    }
            },
        )

    @Test fun independentPartsHaveEmptyRootAndFollowOnlyCitedSegments() {
        val result =
            summaryLinkTree(
                summaries(
                    Summary(
                        listOf(
                            SummarySegment("One theme", listOf(SummarySource.Claim(0, 0))),
                            SummarySegment("Another theme", listOf(SummarySource.Claim(1, 1))),
                        ),
                    ),
                ),
            )
        assertEquals("", result.text)
        assertEquals(listOf("One theme", "Another theme"), result.children.map { it.text })
        assertEquals(
            "First behavior",
            result.children[0]
                .children
                .single()
                .text,
        )
        assertEquals(
            "Second behavior",
            result.children[1]
                .children
                .single()
                .text,
        )
        val leaf = result.children[0].children.single()
        assertTrue(leaf.file && leaf.children.isEmpty())
        assertEquals("a.kt", leaf.owner.path)
        assertTrue(
            result.children[1]
                .children
                .single()
                .file,
        )
    }

    @Test fun commonClaimIsRootAndBranchesToBothFiles() {
        val result =
            summaryLinkTree(
                summaries(
                    Summary(
                        listOf(
                            SummarySegment(
                                "Shared purpose",
                                listOf(
                                    SummarySource.Claim(0, 0),
                                    SummarySource.Claim(1, 1),
                                ),
                            ),
                        ),
                    ),
                ),
            )
        assertEquals("Shared purpose", result.text)
        assertEquals(2, result.children.size)
        assertEquals(listOf("a.kt", "b.kt"), result.children.map { it.owner.path })
        assertEquals(listOf("First behavior", "Second behavior"), result.children.map { it.text })
        assertTrue(result.children.all { it.file })
    }

    @Test fun chainOfSingleEntriesRepeatingOneSummaryReadsOnce() {
        val nested = buildSummaryTree(listOf(ReviewFile("src/main/a.kt", "/repo/src/main/a.kt", null, "modified", "-old\n+new\n", "1")))

        fun summaries(text: (SummaryNode) -> String) =
            ReviewSummaries(
                nested,
                nested.nodes.associate {
                    it.id to
                        Summary(
                            listOf(
                                SummarySegment(
                                    text(it),
                                    listOf(
                                        if (it.kind == SummaryKind.FILE) SummarySource.Rows(1, 1) else SummarySource.Claim(0, 0),
                                    ),
                                ),
                            ),
                        )
                },
            )
        val result = summaryLinkTree(summaries { "Reads storage" })
        assertEquals("Reads storage", result.text)
        assertTrue(result.file && result.children.isEmpty())
        assertEquals("src/main/a.kt", result.directory())

        val differing =
            generateSequence(
                summaryLinkTree(summaries { "Level ${it.id}" }),
            ) { it.children.singleOrNull() }.map { it.text }.toList()
        assertEquals(listOf("Level 0", "Level 1", "Level 2", "Level 3"), differing)
    }

    @Test fun missingSummariesKeepFilesReachable() {
        val result = summaryLinkTree(ReviewSummaries(tree))
        assertEquals(listOf("a.kt", "b.kt"), result.children.map { it.text })
        assertTrue(result.children.all { it.file })
    }

    @Test fun unsummarizedChunkedFileIsAFileLeafWithoutItsPartsProse() {
        val big = files.first()
        val chunked = buildSummaryTree(listOf(big), chunks = { listOf(SourceChunk(0, 1..10, "h0"), SourceChunk(1, 11..20, "h1")) })
        val file = chunked.nodes.single { it.kind == SummaryKind.FILE }
        val first = chunked[file.children[0]]
        val result =
            summaryLinkTree(
                ReviewSummaries(
                    chunked,
                    mapOf(
                        first.id to
                            Summary(
                                listOf(
                                    SummarySegment("Parses input", listOf(SummarySource.Rows(1, 1))),
                                ),
                            ),
                    ),
                ),
            )
        val entry = generateSequence(result) { it.children.singleOrNull() }.first { it.owner == file }
        assertEquals(big.path, entry.text)
        assertTrue(entry.file && entry.children.isEmpty())
    }

    @Test fun summarizedChunkedFileClaimsLeadToTheFileNotItsParts() {
        val big = files.first()
        val chunked = buildSummaryTree(listOf(big), chunks = { listOf(SourceChunk(0, 1..10, "h0"), SourceChunk(1, 11..20, "h1")) })
        val file = chunked.nodes.single { it.kind == SummaryKind.FILE }
        val parts = file.children.map(chunked::get)
        val texts =
            parts.associate { it.id to Summary(listOf(SummarySegment("Part ${it.id}", listOf(SummarySource.Rows(1, 1))))) } +
                (file.id to Summary(listOf(SummarySegment("Whole file", listOf(SummarySource.Claim(0, 0), SummarySource.Claim(1, 0))))))
        val result = summaryLinkTree(ReviewSummaries(chunked, texts))

        fun all(node: SummaryLinkNode): List<SummaryLinkNode> = listOf(node) + node.children.flatMap(::all)
        assertTrue(all(result).none { it.owner.kind == SummaryKind.CHUNK })
        assertTrue(all(result).none { it.text.startsWith("Part ") })
        assertTrue(all(result).any { it.owner == file && it.text == "Whole file" })
    }

    @Test fun missingDirectoriesRemainEntriesWithTheirFiles() {
        val nested = buildSummaryTree(listOf(files.first().copy(path = "src/a.kt"), files.last()))
        val result = summaryLinkTree(ReviewSummaries(nested))
        val folder = result.children.single { it.owner.kind == SummaryKind.DIRECTORY }
        assertEquals("src/", folder.text)
        assertEquals("src", folder.owner.path)
        assertEquals(
            "src/a.kt",
            folder.children
                .single()
                .owner.path,
        )
        assertTrue(folder.children.single().file)
    }

    @Test fun fullSummaryListsShownAncestorsAndMarksOnlyTheRoutesParts() {
        val summaries =
            summaries(
                Summary(
                    listOf(
                        SummarySegment("One theme", listOf(SummarySource.Claim(0, 0))),
                        SummarySegment("Another theme", listOf(SummarySource.Claim(1, 1))),
                    ),
                ),
            )
        val result = summaryLinkTree(summaries)
        val second =
            result.fullSummary(
                tree,
                result.children[1]
                    .children
                    .single()
                    .key,
            )
        assertEquals(listOf(tree.root.id to 0, tree.nodes.single { it.path == "b.kt" }.id to 1), second.map { it.node.id to it.depth })
        assertEquals(listOf(setOf(1), setOf(1)), second.map { it.route })
        val part = result.fullSummary(tree, result.children[0].key)
        assertEquals(listOf(tree.root.id), part.map { it.node.id })
        assertEquals(setOf(0), part.single().route)
        assertTrue(result.fullSummary(tree, "missing").isEmpty())

        // Folders absorbed into the root, and the parts merged into a leaf, read as the entries they show as.
        val nested = buildSummaryTree(listOf(ReviewFile("src/main/a.kt", "/repo/src/main/a.kt", null, "modified", "-old\n+new\n", "1")))
        val repeated =
            ReviewSummaries(
                nested,
                nested.nodes.associate {
                    it.id to
                        Summary(
                            listOf(
                                SummarySegment(
                                    "Reads storage",
                                    listOf(
                                        if (it.kind == SummaryKind.FILE) SummarySource.Rows(1, 1) else SummarySource.Claim(0, 0),
                                    ),
                                ),
                            ),
                        )
                },
            )
        val leaf = summaryLinkTree(repeated)
        val chain = leaf.fullSummary(nested, leaf.key)
        assertEquals(listOf(SummaryKind.ROOT, SummaryKind.FILE), chain.map { it.node.kind })
        assertTrue(chain.all { it.route == setOf(0) })
    }

    @Test fun pathNavigationFindsEveryOccurrenceAndOnlyItsAncestors() {
        val result =
            summaryLinkTree(
                summaries(
                    Summary(
                        listOf(
                            SummarySegment("First route", listOf(SummarySource.Claim(0, 0))),
                            SummarySegment("Second route", listOf(SummarySource.Claim(0, 1))),
                            SummarySegment("Other file", listOf(SummarySource.Claim(1, 0))),
                        ),
                    ),
                ),
            )
        val first = result.children[0]
        val second = result.children[1]
        val expected =
            setOf(
                result.key,
                first.key,
                first.children.single().key,
                second.key,
                second.children.single().key,
            )
        assertEquals(expected, result.pathKeys("a.kt"))
        assertEquals(expected, result.pathKeys(" ./a.kt "))
        assertEquals(expected, result.pathKeys("\"/repo/a.kt\""))
        assertEquals(expected, result.pathKeys("\\repo\\a.kt"))
        assertTrue(result.pathKeys("missing/a.kt").isEmpty())
        assertTrue(result.pathKeys("kt").isEmpty())
        assertTrue(result.pathKeys("").isEmpty())
    }

    @Test fun filteringHidesClaimBranchesWhoseCitedFilesAreAllHidden() {
        val single =
            summaryLinkTree(
                summaries(
                    Summary(
                        listOf(
                            SummarySegment("One theme", listOf(SummarySource.Claim(0, 0))),
                            SummarySegment("Another theme", listOf(SummarySource.Claim(1, 1))),
                        ),
                    ),
                ),
            ) { it.path != "a.kt" }
        assertEquals("Another theme", single.text)
        assertEquals(listOf("b.kt"), single.children.map { it.owner.path })

        val multi =
            summaryLinkTree(
                summaries(
                    Summary(
                        listOf(
                            SummarySegment("One theme", listOf(SummarySource.Claim(0, 0))),
                            SummarySegment("Another theme", listOf(SummarySource.Claim(1, 0))),
                            SummarySegment("Third theme", listOf(SummarySource.Claim(1, 1))),
                        ),
                    ),
                ),
            ) { it.path != "a.kt" }
        assertEquals(listOf("Another theme", "Third theme"), multi.children.map { it.text })
        assertEquals(listOf("b.kt", "b.kt"), multi.children.flatMap { it.children }.map { it.owner.path })
    }

    @Test fun fuzzyFilteringFollowsClaimsThroughHiddenGroups() {
        val grouped =
            buildSummaryTree(
                listOf("Target.kt", "other.kt", "extra.kt").map { files.first().copy(path = it) },
                maxChildren = 2,
            )
        val group = grouped.nodes.first { it.kind == SummaryKind.GROUP }
        assertEquals("Target.kt", grouped[group.children.first()].path)
        val summaries =
            ReviewSummaries(
                grouped,
                grouped.nodes.associate { node ->
                    val sources =
                        if (node.kind == SummaryKind.FILE) {
                            listOf(SummarySource.Rows(1, 1))
                        } else {
                            node.children.indices.map { SummarySource.Claim(it, 0) }
                        }
                    node.id to Summary(listOf(SummarySegment("Handles input at level ${node.id}", sources)))
                },
            )
        val state = ChangeSummariesViewState().apply { fuzzy = "Target.kt" }
        assertFalse(state.shows(group, summaries))
        val result = summaryLinkTree(summaries) { state.shows(it, summaries) }
        assertEquals("Target.kt", generateSequence(result) { it.children.singleOrNull() }.last().owner.path)
    }
}
