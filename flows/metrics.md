# Metrics flow

Metrics in Diff Review compares code before and after a change, while Metrics in [Code Review](code-review.md) analyzes the current state of the selected scope. Both views offer a high-level summary of structural metrics, function complexity, and scoped per-commit metric trends, with paths back to the relevant code or diffs.

Entry points for further exploration:

- [SemanticChanges.kt](../src/main/kotlin/dev/insight/diff/SemanticChanges.kt) — comparison data and analysis
- [MetricsCanvasCards.kt](../src/main/kotlin/dev/insight/diff/MetricsCanvasCards.kt) — diff metrics cards and navigation
- [CodeMetricsView.kt](../src/main/kotlin/dev/insight/codereview/CodeMetricsView.kt) — current-state code metrics, complexity ranking, and trend card
- [SemanticMetrics.kt](../src/main/kotlin/dev/insight/diff/SemanticMetrics.kt) — structural and complexity metric calculation
- [MetricTrend.kt](../src/main/kotlin/dev/insight/diff/MetricTrend.kt) — commit-range history and cumulative metric trend calculation
