package dev.insight.context

import dev.insight.agent.SourceSide
import dev.insight.model.ReviewFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextSummaryScopesTest {
    private fun reviewFile(path: String = "src/A.kt") =
        ReviewFile(path, "/repo/$path", null, "modified", "@@ -1 +1 @@\n-old\n+new\n", "fp-$path", "old\n", "new\n")

    @Test
    fun fileDiffAndChangeScopesInsertTheirSummariesInOrder() {
        val fileA = reviewFile("src/A.kt")
        val fileB = reviewFile("src/B.kt")
        val candidates = diffScopes(fileA, line = 1, side = SourceSide.AFTER, symbols = emptyList(), allFiles = listOf(fileA, fileB))
        val lookup =
            object : ContextSummaryLookup {
                override fun fileDiffSummary(path: String) = if (path == "src/A.kt") "Updates A." else null

                override fun changeSummary(files: List<String>) = if (files == listOf("src/A.kt", "src/B.kt")) "Overall change." else null
            }

        val enriched = appendSummaryScopes(candidates, lookup)
        assertEquals(
            listOf(
                ContextScopeKind.LINE,
                ContextScopeKind.HUNK,
                ContextScopeKind.FILE_DIFF,
                ContextScopeKind.SUMMARY,
                ContextScopeKind.FILE,
                ContextScopeKind.CHANGE,
                ContextScopeKind.SUMMARY,
            ),
            enriched.map { it.kind },
        )
        val fileSummary = enriched[3]
        assertEquals("Diff summary of A.kt", fileSummary.label)
        assertEquals("src/A.kt", fileSummary.path)
        assertEquals("Updates A.", fileSummary.text)
        assertEquals(false, fileSummary.isPatch)

        val changeSummary = enriched[6]
        assertEquals("Change summary", changeSummary.label)
        assertEquals(null, changeSummary.path)
        assertEquals(listOf("src/A.kt", "src/B.kt"), changeSummary.files)
        assertEquals("Overall change.", changeSummary.text)
    }

    @Test
    fun sourceFileAndDirectoryScopesInsertSummaries() {
        val fileCandidates =
            sourceScopes(
                "src/A.kt",
                "/repo/src/A.kt",
                "val x = 1\n",
                line = 1,
                selection = null,
                symbols = emptyList(),
                vcsHunk = null,
            )
        val dirScope =
            CodeContext(
                ContextScopeKind.DIRECTORY,
                "Directory src",
                "src",
                "/repo/src",
                null,
                SourceSide.CURRENT,
                "A.kt\n",
                files = listOf("src/A.kt"),
            )
        val lookup =
            object : ContextSummaryLookup {
                override fun fileSummary(
                    path: String,
                    absolutePath: String?,
                ) = "Defines x."

                override fun directorySummary(
                    path: String,
                    absolutePath: String?,
                ) = "Holds A."
            }

        val enrichedFile = appendSummaryScopes(fileCandidates, lookup)
        assertEquals(listOf(ContextScopeKind.LINE, ContextScopeKind.FILE, ContextScopeKind.SUMMARY), enrichedFile.map { it.kind })
        assertEquals("Summary of A.kt", enrichedFile.last().label)
        assertEquals("Defines x.", enrichedFile.last().text)

        val enrichedDir = appendSummaryScopes(listOf(dirScope), lookup)
        assertEquals(listOf(ContextScopeKind.DIRECTORY, ContextScopeKind.SUMMARY), enrichedDir.map { it.kind })
        assertEquals("Summary of src", enrichedDir.last().label)
        assertEquals("Holds A.", enrichedDir.last().text)
    }

    @Test
    fun standaloneDiffAttachesDiffSummaryToFileScopeAndBeforeSideSkipsCodeSummary() {
        val fileAfter =
            CodeContext(
                ContextScopeKind.FILE,
                "File A.kt",
                "src/A.kt",
                "/repo/src/A.kt",
                null,
                SourceSide.AFTER,
                "new\n",
            )
        val fileBefore =
            CodeContext(
                ContextScopeKind.FILE,
                "File A.kt",
                "src/A.kt",
                "/repo/src/A.kt",
                null,
                SourceSide.BEFORE,
                "old\n",
            )
        val lookup =
            object : ContextSummaryLookup {
                override fun fileDiffSummary(path: String) = "Diff prose."

                override fun fileSummary(
                    path: String,
                    absolutePath: String?,
                ) = "Code prose."
            }

        val enrichedAfter = appendSummaryScopes(listOf(fileAfter), lookup)
        assertEquals(listOf("File A.kt", "Diff summary of A.kt", "Summary of A.kt"), enrichedAfter.map { it.label })

        val enrichedBefore = appendSummaryScopes(listOf(fileBefore), lookup)
        assertEquals(listOf("File A.kt", "Diff summary of A.kt"), enrichedBefore.map { it.label })
    }

    @Test
    fun standaloneDiffMatchesKnownRevisionsAndStatus() {
        val added = reviewFile().copy(status = "added", before = "", after = "new\r\n")
        val diff = EditorDiffSummary(added.path, added.absolutePath, "", "new\n", "added", "Before", "After")

        assertTrue(diff.matches(added))
        assertFalse(diff.matches(added.copy(status = "modified")))
        assertFalse(diff.matches(added.copy(before = null)))
        assertFalse(diff.matches(added.copy(absolutePath = "/attached/${added.path}")))

        val deleted = added.copy(status = "deleted", before = "old\n", after = "")
        val deletion = EditorDiffSummary(deleted.path, deleted.absolutePath, "old\n", "", "deleted", "Before", "After")
        assertTrue(deletion.matches(deleted))
        assertFalse(deletion.matches(deleted.copy(after = null)))
    }

    @Test
    fun blankOrMissingSummariesReturnOriginalListAndPreserveDefaultIndex() {
        val candidates =
            sourceScopes(
                "src/A.kt",
                null,
                "val x = 1\n",
                line = 1,
                selection = null,
                symbols = emptyList(),
                vcsHunk = null,
            )
        val blankLookup =
            object : ContextSummaryLookup {
                override fun fileSummary(
                    path: String,
                    absolutePath: String?,
                ) = "   \n"
            }
        assertSame(candidates, appendSummaryScopes(candidates, blankLookup))

        val dirFirst = CodeContext(ContextScopeKind.DIRECTORY, "Directory src", "src", null, null, SourceSide.CURRENT, "")
        val lineSecond = CodeContext(ContextScopeKind.LINE, "Line 1", "src/A.kt", null, 1..1, SourceSide.CURRENT, "x")
        val pick = ContextPick(ContextOrigin.OTHER, listOf(dirFirst, lineSecond), ContextData(), defaultIndex = 1)
        val enrichedPick =
            withSummaryScopes(
                pick,
                object : ContextSummaryLookup {
                    override fun directorySummary(
                        path: String,
                        absolutePath: String?,
                    ) = "Dir summary"
                },
            )
        assertEquals(
            listOf(ContextScopeKind.DIRECTORY, ContextScopeKind.SUMMARY, ContextScopeKind.LINE),
            enrichedPick.candidates.map { it.kind },
        )
        assertEquals(2, enrichedPick.defaultIndex)
        assertSame(lineSecond, enrichedPick.candidates[enrichedPick.defaultIndex])

        // Already-enriched lists are returned unchanged.
        assertSame(
            enrichedPick.candidates,
            appendSummaryScopes(
                enrichedPick.candidates,
                object : ContextSummaryLookup {
                    override fun directorySummary(
                        path: String,
                        absolutePath: String?,
                    ) = "Another"
                },
            ),
        )
    }
}
