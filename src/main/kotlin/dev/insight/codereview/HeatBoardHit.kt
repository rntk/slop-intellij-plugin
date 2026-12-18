package dev.insight.codereview

internal data class HeatBoardHit(
    val file: HeatFile,
    val name: String,
    val line: Int? = null,
    val column: Int? = null,
)
