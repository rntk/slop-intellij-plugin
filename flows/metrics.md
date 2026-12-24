# Metrics flow

The Metrics hub tile in Diff Review and [Code Review](code-review.md) opens a category tab with three tiles. Each tile opens its own editor tab.

- **Metrics** shows structural metric totals. Diff Review compares both sides of the change, and Code Review shows totals for the current scope.
- **Complexity** compares function complexity across the change in Diff Review and ranks functions by complexity in Code Review.
- **Trend** plots the selected metric across a Git commit range.

The views link back to the relevant code or diffs.

Entry points for further exploration:

- [SemanticChanges.kt](../src/main/kotlin/dev/insight/diff/SemanticChanges.kt) — comparison data and analysis
- [MetricsCanvasCards.kt](../src/main/kotlin/dev/insight/diff/MetricsCanvasCards.kt) — diff metrics cards and navigation
- [CodeMetricsView.kt](../src/main/kotlin/dev/insight/codereview/CodeMetricsView.kt) — current-state code metrics, complexity ranking, and trend card
- [SemanticMetrics.kt](../src/main/kotlin/dev/insight/diff/SemanticMetrics.kt) — structural and complexity metric calculation
- [MetricTrend.kt](../src/main/kotlin/dev/insight/diff/MetricTrend.kt) — commit-range history and cumulative metric trend calculation
- [MetricTrendController.kt](../src/main/kotlin/dev/insight/diff/MetricTrendController.kt) — trend loading, cancellation and commit diffs for both review hubs
