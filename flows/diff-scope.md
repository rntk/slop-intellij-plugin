# Start page flow

The **Diff** tile in Diff Review and the **Scope** tile in Code Review reopen the shared Start page on that review's current source. Its two columns show everything at once: choose what to review on the left, and see its files and the analyses to generate on the right.

- **What do you want to review?** One list holds the sources of both reviews, so the source decides whether a diff or a code review starts. A source shows its inputs only while it is picked.
  - **Changes.** Uncommitted changes, everything since a revision, two revisions, or a branch's changes since its merge base. For Git comparisons, an **Included commits** section above **Start review** lists the commits in the range with their messages/comments, short hashes, authors, and relative dates, flags reversed or diverged ranges, and offers a one-click swap for Base and Target.
  - **Code.** The whole project, or a folder or an entry file with its project dependencies.
- **Files.** The right column follows the picked source, and its inputs half a second after the last edit. Open a file to inspect it, include untracked files, or choose **Use as Scope** on a folder to narrow the review. A source that cannot be listed yet says why instead.
- **Generate.** The analyses to run once the review starts. Each review remembers its own.

**Start review**, Enter on a source or in its inputs, or a double-click on a source starts the review.

The whole page works from the keyboard. The arrow keys pick a source, and Tab goes on to its inputs, **Start review**, the files, the analyses and the tools, in reading order.

Picking a source only previews it: a running review keeps its source, notes, chat and runs until another one starts. A diff preview loads apart from the review and does not follow edits; **Refresh** reads it again. A scope preview lists paths without reading files, and waits while the code review is still reading its own. If a comparison cannot be loaded after the review started, the Start page comes back with the reason.

The page remembers the last source started, with its revisions or path, for the next session.

**Start review** opens the corresponding hub. If analyses are checked, **Start review and generate** also queues them to run in the background.

Entry points for further exploration

- [ReviewLauncher.kt](../src/main/kotlin/dev/insight/review/ui/ReviewLauncher.kt) — the page, its list of sources and when to preview
- [ReviewStartScreen.kt](../src/main/kotlin/dev/insight/review/ui/ReviewStartScreen.kt) — the right column: files and analyses
- [ReviewStartSources.kt](../src/main/kotlin/dev/insight/review/ui/ReviewStartSources.kt) — what a review offers to the list
- [ReadingOrderFocus.kt](../src/main/kotlin/dev/insight/ui/ReadingOrderFocus.kt) — the order Tab follows on the page
- [DiffReviewPreview.kt](../src/main/kotlin/dev/insight/diff/DiffReviewPreview.kt) — files of a comparison picked but not reviewed yet
- [DiffReviewPanel.kt](../src/main/kotlin/dev/insight/diff/DiffReviewPanel.kt) — comparisons and changed files
- [CodeReviewPanel.kt](../src/main/kotlin/dev/insight/codereview/CodeReviewPanel.kt) — scopes and file browsing
