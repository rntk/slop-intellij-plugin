package dev.insight.diff

/** The selection line of a chart node: its kind and name, its location when it has one, and how the diff changed it. */
internal fun flowNodeLine(
    kind: String,
    name: String,
    location: String,
    changeLabel: String,
): String = listOfNotNull("${kind.lowercase()} $name", location.ifEmpty { null }, changeLabel).joinToString(" · ")

/** Whether every charted file still has the modification stamp the chart was read at; a file with no current stamp has changed. */
internal fun stampsUnchanged(
    stamps: Map<String, Long>,
    currentStamp: (String) -> Long?,
): Boolean = stamps.all { (path, stamp) -> currentStamp(path) == stamp }
