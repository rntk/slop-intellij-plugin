# Metrics flow

Metrics in Diff Review compares code before and after a change, and tracks how semantic metrics evolve across a Git commit range. It offers a high-level view of structural change, function complexity, and per-commit metric trends, with paths from the overview back to the relevant diffs.

Entry points for further exploration:

- [SemanticChanges.kt](../src/main/kotlin/dev/insight/diff/SemanticChanges.kt) — comparison data and analysis
- [SemanticChangesView.kt](../src/main/kotlin/dev/insight/diff/SemanticChangesView.kt) — metrics views and navigation
- [MetricTrend.kt](../src/main/kotlin/dev/insight/diff/MetricTrend.kt) — commit-range history and cumulative metric trend calculation
- [MetricTrendChart.kt](../src/main/kotlin/dev/insight/diff/MetricTrendChart.kt) — commit trend line chart and interaction
