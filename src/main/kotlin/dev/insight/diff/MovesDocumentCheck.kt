package dev.insight.diff

import dev.insight.InsightBundle

/** Whether a verdict speaks for a move, against it, or there is none. */
internal enum class CheckTone { MOVED, NOT_MOVED, NEUTRAL, ERROR }

/** What the moves document's bar says about the checks of its moves, and what its Verify button does next. */
internal class MovesDocumentCheck(
    /** The verdict of the selected move, or of all moves while none is selected; null before there is one. */
    val text: String?,
    val tone: CheckTone,
    val tooltip: String?,
    val checking: Boolean,
    val action: String,
    val actionTooltip: String,
    /** The moves between files the button asks about. */
    val toVerify: List<MoveSelection>,
) {
    companion object {
        /** Reads the checks of the moves of [blocks], all from one source file, with [selected] being read. */
        fun of(
            blocks: List<MovedBlock>,
            selected: MovedBlock?,
            checks: (MoveSelection) -> MoveCheck?,
        ): MovesDocumentCheck {
            val byMove = blocks.map { it.selection }.distinct().associateWith(checks)
            val open = byMove.filterValues { it == null || it is MoveCheck.Failed }.keys.toList()
            val checking = byMove.values.any { it == MoveCheck.Checking }
            val failed = byMove.values.filterIsInstance<MoveCheck.Failed>()
            val (action, actionTooltip) =
                when {
                    checking -> "verifying" to "verify.tooltip"
                    open.isEmpty() -> "again" to "again.tooltip"
                    failed.size == open.size -> "retry" to "verify.tooltip"
                    else -> "verify" to "verify.tooltip"
                }
            val summary = summary(blocks, byMove)
            val selectedCheck = selected?.let { byMove[it.selection] }
            val (text, tone) =
                when (selectedCheck) {
                    is MoveCheck.Done -> moveBlockSummary(selectedCheck, selected) to toneOf(selectedCheck.verdicts[selected])
                    is MoveCheck.Failed -> message("failed") to CheckTone.ERROR
                    else ->
                        when {
                            selected != null -> null to CheckTone.NEUTRAL
                            summary != null -> summary to CheckTone.NEUTRAL
                            failed.isNotEmpty() -> message("failed") to CheckTone.ERROR
                            else -> null to CheckTone.NEUTRAL
                        }
                }
            return MovesDocumentCheck(
                text,
                tone,
                if (tone == CheckTone.ERROR) (selectedCheck as? MoveCheck.Failed ?: failed.first()).message else summary,
                checking,
                message(action),
                message(actionTooltip),
                open.ifEmpty { byMove.keys.toList() },
            )
        }

        /** How many of the answered [blocks] look moved, and how many have no answer: pending, failed, or too large. */
        private fun summary(
            blocks: List<MovedBlock>,
            checks: Map<MoveSelection, MoveCheck?>,
        ): String? {
            if (checks.values.none { it is MoveCheck.Done }) return null
            val verdicts = blocks.mapNotNull { (checks[it.selection] as? MoveCheck.Done)?.verdicts?.get(it) }
            val unanswered = blocks.size - verdicts.size
            return listOfNotNull(
                if (verdicts.isEmpty()) null else message("summary", verdicts.count { it.likely }, verdicts.size),
                if (unanswered == 0) null else message("unanswered", unanswered),
            ).joinToString(" · ")
        }

        private fun toneOf(verdict: MoveVerdict?) =
            when {
                verdict == null -> CheckTone.NEUTRAL
                verdict.likely -> CheckTone.MOVED
                else -> CheckTone.NOT_MOVED
            }

        private fun message(
            key: String,
            vararg args: Any,
        ) = InsightBundle.message("diff.moves.document.check.$key", *args)
    }
}

/** The files a block moved between, by which its checks are kept. */
internal val MovedBlock.selection: MoveSelection get() = MoveSelection(from, to)
