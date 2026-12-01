package dev.insight.review.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.CodeReviewTab
import dev.insight.codereview.codeFile
import dev.insight.codereview.codeSnapshot
import dev.insight.diff.DiffReviewTab
import dev.insight.diff.ReviewFile
import dev.insight.diff.ReviewSnapshot
import dev.insight.review.CanvasTabKey
import dev.insight.review.errors.ErrorHandlingAnalyzer
import dev.insight.review.errors.ErrorHandlingKind
import dev.insight.review.errors.ErrorHandlingResult
import dev.insight.testing.runBlockingWithTimeout

class ErrorHandlingPageTest : BasePlatformTestCase() {
    fun `test code review tree filtering stepping and snippet mode`() {
        val javaSource = """
            package demo;
            public class Alpha {
                void first() {
                    try {
                        step();
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            }
        """.trimIndent() + "\n"

        val ktSource = """
            package demo
            fun beta(x: String?) {
                requireNotNull(x)
            }
        """.trimIndent() + "\n"

        val files = listOf(
            codeFile("src/demo/Alpha.java", javaSource),
            codeFile("src/demo/Beta.kt", ktSource),
        )
        val report = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(files) }
        assertEquals(3, report.totalRanges)

        var opened: Pair<String, Int>? = null
        val page = ErrorHandlingPage(
            project = project,
            onClose = {},
            onOpenInEditor = { path, line -> opened = path to line },
        )
        try {
            ApplicationManager.getApplication().invokeAndWait {
                assertEquals("Previous error-handling occurrence", page.prevButton.accessibleContext.accessibleName)
                assertEquals("Next error-handling occurrence", page.nextButton.accessibleContext.accessibleName)
                page.show(ErrorHandlingCard(files, ErrorHandlingResult.Ready(report), isDiff = false, revision = 1))
                assertEquals(3, page.itemCount())
                assertEquals("src/demo/Alpha.java", page.currentItem()?.file?.path)
                assertEquals(ErrorHandlingKind.TRY_CATCH, page.currentItem()?.range?.kind)

                // Step forward through all 3 items and wrap around
                page.step(1)
                assertEquals(ErrorHandlingKind.THROW_RAISE, page.currentItem()?.range?.kind)
                page.step(1)
                assertEquals("src/demo/Beta.kt", page.currentItem()?.file?.path)
                assertEquals(ErrorHandlingKind.ASSERTION, page.currentItem()?.range?.kind)
                page.step(1)
                assertEquals("src/demo/Alpha.java", page.currentItem()?.file?.path)

                // Step backward wraps to last item
                page.step(-1)
                assertEquals("src/demo/Beta.kt", page.currentItem()?.file?.path)

                // Open in editor callback
                page.openEditorButton.doClick()
                assertEquals("src/demo/Beta.kt" to 3, opened)

                // Switch to Snippet mode
                page.setViewMode(ErrorViewMode.SNIPPET)
                assertEquals(ErrorViewMode.SNIPPET, page.viewModeCombo.selectedItem)

                // Filter by kind
                page.setKindFilter(ErrorHandlingKind.THROW_RAISE)
                assertEquals(1, page.itemCount())
                assertEquals(ErrorHandlingKind.THROW_RAISE, page.currentItem()?.range?.kind)
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test diff review changedOnly filter and diff mode`() {
        val before = """
            package demo;
            public class Diffed {
                void old() {
                    try { a(); } catch (Exception e) {}
                }
            }
        """.trimIndent() + "\n"

        val after = """
            package demo;
            public class Diffed {
                void old() {
                    try { a(); } catch (Exception e) {}
                }
                void added() {
                    throw new IllegalArgumentException("bad");
                }
            }
        """.trimIndent() + "\n"

        val patch = """
            @@ -4,2 +4,5 @@
                     try { a(); } catch (Exception e) {}
                 }
            +    void added() {
            +        throw new IllegalArgumentException("bad");
            +    }
             }
        """.trimIndent() + "\n"

        val reviewFile = ReviewFile("src/demo/Diffed.java", "/p/src/demo/Diffed.java", null, "modified", patch, "fp", before, after)
        val report = runBlockingWithTimeout { ErrorHandlingAnalyzer(project).analyze(listOf(reviewFile)) }

        val page = ErrorHandlingPage(project = project, onClose = {}, onOpenInEditor = { _, _ -> })
        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ErrorHandlingCard(listOf(reviewFile), ErrorHandlingResult.Ready(report), isDiff = true, revision = 1))
                assertTrue(page.changedOnlyCheckBox.isVisible)
                assertEquals(2, page.itemCount())
                assertEquals(ErrorViewMode.DIFF, page.viewModeCombo.selectedItem)

                page.changedOnlyCheckBox.doClick()
                assertEquals(1, page.itemCount())
                assertEquals(ErrorHandlingKind.THROW_RAISE, page.currentItem()?.range?.kind)
                assertTrue(page.currentItem()?.range?.inDiff == true)

                page.setViewMode(ErrorViewMode.FULL_FILE)
                assertEquals(ErrorViewMode.FULL_FILE, page.viewModeCombo.selectedItem)
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test Errors handling tile is present and opens card in CodeReviewTab and DiffReviewTab`() {
        val ktSource = "fun boom() { throw IllegalStateException(\"x\") }\n"
        val codeTab = CodeReviewTab(project, null, { emptyList() }, { _, _ -> })
        try {
            ApplicationManager.getApplication().invokeAndWait {
                codeTab.update(codeSnapshot(codeFile("src/Boom.kt", ktSource)))
                assertTrue("view-error-handling" in codeTab.tileGrid.tiles.map { it.id })
                assertTrue("Errors handling" in viewLabels(codeTab))

                chooseView(codeTab, "Errors handling")
                assertEquals(CanvasTabKey.ErrorHandling, codeTab.canvas.selectedKey)
                assertTrue(codeTab.state.errorHandlingVisible)
                assertEquals("Errors handling", shownView(codeTab))
            }
            PlatformTestUtil.waitWithEventsDispatching("CodeReviewTab error handling scan should finish", {
                tileStats(codeTab, "view-error-handling") == listOf("1 occurrence", "1 file")
            }, 10)
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(codeTab) }
        }

        val diffTab = DiffReviewTab(project, null, { emptyList() }, {})
        try {
            ApplicationManager.getApplication().invokeAndWait {
                val rf = ReviewFile("src/Boom.kt", "/p/src/Boom.kt", null, "added", "@@ -0,0 +1 @@\n+$ktSource", "fp", "", ktSource)
                diffTab.update(ReviewSnapshot(listOf(rf), emptyList()))
                assertTrue("view-error-handling" in diffTab.tileGrid.tiles.map { it.id })
                assertTrue("Errors handling" in viewLabels(diffTab))

                chooseView(diffTab, "Errors handling")
                assertEquals(CanvasTabKey.ErrorHandling, diffTab.canvas.selectedKey)
                assertTrue(diffTab.state.errorHandlingVisible)
                assertEquals("Errors handling", shownView(diffTab))
            }
            PlatformTestUtil.waitWithEventsDispatching("DiffReviewTab error handling scan should finish", {
                tileStats(diffTab, "view-error-handling") == listOf("1 occurrence", "1 file")
            }, 10)
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(diffTab) }
        }
    }
}
