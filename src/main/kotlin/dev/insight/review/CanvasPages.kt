package dev.insight.review

/** The view pages on a review's canvas, in the order they were opened; the Wall shows while [wallScope] is set. EDT only. */
internal class CanvasPages {
    private val shown = linkedSetOf<CanvasTabKey>()

    /** The scope of the wall while it is on the canvas. */
    var wallScope: WallScope? = null
        private set

    operator fun contains(key: CanvasTabKey): Boolean = key in shown

    fun show(key: CanvasTabKey) {
        shown += key
    }

    fun hide(key: CanvasTabKey) {
        shown -= key
    }

    fun showWall(scope: WallScope) {
        wallScope = scope
    }

    fun clear() {
        shown.clear()
        wallScope = null
    }

    val visibleSummaryPages: Set<CanvasTabKey.SummaryPage> get() = visible()

    val visibleTopicPages: Set<CanvasTabKey.TopicPage> get() = visible()

    val visibleDeepTopicsPages: Set<CanvasTabKey.DeepTopicsPage> get() = visible()

    val visibleGroupingPages: Set<CanvasTabKey.GroupingPage> get() = visible()

    val visibleChartPages: Set<CanvasTabKey.ChartPage> get() = visible()

    val visibleCodeWordPages: Set<CanvasTabKey.CodeWordPage> get() = visible()

    val visibleMetricPages: Set<CanvasTabKey.MetricPage> get() = visible()

    val visibleSafetyPages: Set<CanvasTabKey.SafetyPage> get() = visible()

    val visibleMovePages: Set<CanvasTabKey.MovePage> get() = visible()

    val visibleWordPages: Set<CanvasTabKey.DiffWordPage> get() = visible()

    private inline fun <reified K : CanvasTabKey> visible(): Set<K> = shown.filterIsInstanceTo(linkedSetOf())
}
