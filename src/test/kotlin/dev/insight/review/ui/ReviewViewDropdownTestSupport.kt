package dev.insight.review.ui

/** The tiles of [tab]'s views, without the source and chat tiles. */
private fun viewTiles(tab: ReviewWorkspace<*, *>): List<ReviewTile> =
    tab.tileGrid.tiles.filter { it.id != SOURCE_TILE && it.id != CHAT_TILE }

/** Clicks [label]'s view tile in [tab]; disabled tiles do nothing. */
internal fun chooseView(
    tab: ReviewWorkspace<*, *>,
    label: String,
) {
    tab.tileGrid.click(viewTiles(tab).single { it.title == label }.id)
}

/** Opens [categoryLabel]'s category screen and clicks the subview tile with [subViewLabel]; disabled tiles do nothing. */
internal fun chooseCategorySubView(
    tab: ReviewWorkspace<*, *>,
    categoryLabel: String,
    categoryKey: dev.insight.review.CanvasTabKey,
    subViewLabel: String,
) {
    chooseView(tab, categoryLabel)
    val category = tab.categoryScreen(categoryKey)
    category.tileGrid.click(
        category.tileGrid.tiles
            .single { it.title == subViewLabel }
            .id,
    )
}

/** Opens the Summaries category and clicks the subview tile with [label]; disabled tiles do nothing. */
internal fun chooseSummarySubView(
    tab: ReviewWorkspace<*, *>,
    label: String,
) = chooseCategorySubView(tab, "Summaries", dev.insight.review.CanvasTabKey.Summaries, label)

/** Opens the File tree category and clicks the subview tile with [label]; disabled tiles do nothing. */
internal fun chooseFileTreeSubView(
    tab: ReviewWorkspace<*, *>,
    label: String,
) = chooseCategorySubView(tab, "File tree", dev.insight.review.CanvasTabKey.FileTree, label)

/** Opens the Words category and clicks the subview tile with [label]; disabled tiles do nothing. */
internal fun chooseWordsSubView(
    tab: ReviewWorkspace<*, *>,
    label: String,
) = chooseCategorySubView(tab, "Words", dev.insight.review.CanvasTabKey.Words, label)

/** Opens the Charts category and clicks the subview tile with [label]; disabled tiles do nothing. */
internal fun chooseChartsSubView(
    tab: ReviewWorkspace<*, *>,
    label: String,
) = chooseCategorySubView(tab, "Charts", dev.insight.review.CanvasTabKey.Charts, label)

/** The titles of [tab]'s view tiles, in order. */
internal fun viewLabels(tab: ReviewWorkspace<*, *>): List<String> = viewTiles(tab).map { it.title }

/** The title of the selected view tile: the view whose page the editor shows. */
internal fun shownView(tab: ReviewWorkspace<*, *>): String? =
    tab.tileGrid.selectedId?.let { id -> viewTiles(tab).singleOrNull { it.id == id }?.title }

/** Whether every view tile of [tab] can be opened. */
internal fun viewsEnabled(tab: ReviewWorkspace<*, *>): Boolean = viewTiles(tab).all { tab.tileGrid.isTileEnabled(it.id) }

/** The stats on [tab]'s tile [id] after an immediate refresh, as "value label" texts. */
internal fun tileStats(
    tab: ReviewWorkspace<*, *>,
    id: String,
): List<String> {
    tab.refreshTiles()
    return statTexts(tab.tileGrid.tileComponents.getValue(id))
}

private fun statTexts(tile: java.awt.Container): List<String> {
    val labels =
        generateSequence(listOf<java.awt.Component>(tile)) { level ->
            level.filterIsInstance<java.awt.Container>().flatMap { it.components.toList() }.takeIf { it.isNotEmpty() }
        }.flatten().filterIsInstance<javax.swing.JLabel>().toList()
    val values = labels.filter { it.name == "review-tile-stat-value" }
    val names = labels.filter { it.name == "review-tile-stat-label" }
    return values.zip(names) { value, name -> "${value.text} ${name.text}" }
}
