package dev.insight.codereview

import com.intellij.codeInsight.codeVision.CodeVisionAnchorKind
import com.intellij.codeInsight.codeVision.CodeVisionEntry
import com.intellij.codeInsight.codeVision.CodeVisionRelativeOrdering
import com.intellij.codeInsight.codeVision.settings.CodeVisionGroupSettingProvider
import com.intellij.codeInsight.codeVision.ui.model.ClickableTextCodeVisionEntry
import com.intellij.codeInsight.hints.codeVision.DaemonBoundCodeVisionProvider
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.LightVirtualFile
import kotlinx.coroutines.CancellationException
import java.lang.ref.WeakReference

private val LOG = logger<DeepTopicsCodeVisionProvider>()

/** What the code vision shows above one classified atom; [line] is 1-based. */
internal data class DeepTopicLens(
    val line: Int,
    val text: String,
    val tooltip: String,
    val stale: Boolean,
)

/** Lenses for the current [units] that have saved [entries], one per atom, in line order. */
internal fun deepTopicLenses(
    units: List<DeepTopicSource>,
    entries: List<DeepTopicEntry>,
): List<DeepTopicLens> =
    matchDeepTopics(units, entries).sortedBy { it.unit.firstLine }.map { match ->
        val levels = match.entry.topic.split(" > ")
        val shown = levels.takeLast(2).joinToString(" › ")
        val tooltip =
            buildString {
                append("<html><b>Deep topic:</b> ").append(StringUtil.escapeXmlEntities(levels.joinToString(" › ")))
                match.entry.reason?.let { append("<br><br>").append(StringUtil.escapeXmlEntities(it)) }
                if (match.stale) append("<br><br><i>The code changed since it was classified. Classify again to refresh.</i>")
                append("<br><br>Click to open Deep topics for this file.</html>")
            }
        DeepTopicLens(match.unit.firstLine, if (match.stale) "$shown (outdated)" else shown, tooltip, match.stale)
    }

/**
 * Shows the saved Deep topic of each function, method, or type above its declaration. Atoms are extracted again from
 * the editor's text, so lenses follow edits and mark atoms whose code changed since they were classified.
 */
internal class DeepTopicsCodeVisionProvider : DaemonBoundCodeVisionProvider {
    override val id: String get() = ID
    override val groupId: String get() = ID
    override val name: String get() = "Deep topics"
    override val defaultAnchor: CodeVisionAnchorKind get() = CodeVisionAnchorKind.Default
    override val relativeOrderings: List<CodeVisionRelativeOrdering> get() = emptyList()

    override fun computeForEditor(
        editor: Editor,
        file: PsiFile,
    ): List<Pair<TextRange, CodeVisionEntry>> {
        val virtual = file.viewProvider.virtualFile
        if (!file.isPhysical || virtual is LightVirtualFile) return emptyList()
        val project = file.project
        val saved = DeepTopicsIndex.getInstance(project).core.entries(virtual.path) ?: return emptyList()
        val document = editor.document
        if (!PsiDocumentManager.getInstance(project).isCommitted(document)) return emptyList()
        val filePath = saved.filePath.ifEmpty { virtual.name }
        val stamp = document.modificationStamp
        val lenses =
            saved.cachedLenses
                ?.takeIf { it.stamp == stamp && it.document.get() === document && it.path == virtual.path }
                ?.lenses
                ?: run {
                    val text = document.immutableCharSequence.toString()
                    val outline =
                        try {
                            codeStructure(file, text)?.outline
                        } catch (e: Throwable) {
                            if (e is ControlFlowException || e is CancellationException) throw e
                            LOG.warn("Could not parse PSI outline for ${virtual.path}", e)
                            return emptyList()
                        }
                    val units = extractDeepTopicUnitsFromOutline(filePath, virtual.path, text, outline)
                    deepTopicLenses(units, saved.entries).also {
                        saved.cachedLenses = CachedDeepTopicLenses(WeakReference(document), stamp, virtual.path, it)
                    }
                }
        val target = DeepTopicsTarget.File(filePath, virtual.path, virtual.name)
        return lenses.mapNotNull { lens ->
            val line = lens.line - 1
            if (line !in 0 until document.lineCount) return@mapNotNull null
            val range = TextRange(document.getLineStartOffset(line), document.getLineEndOffset(line))
            range to
                ClickableTextCodeVisionEntry(
                    lens.text,
                    id,
                    { _, _ -> openDeepTopics(project, target) },
                    null,
                    lens.text,
                    lens.tooltip,
                    emptyList(),
                )
        }
    }

    companion object {
        const val ID = "insight.deep.topics"
    }
}

/** Reuses computed lenses while the saved classification and document version are current. */
internal class CachedDeepTopicLenses(
    val document: WeakReference<Document>,
    val stamp: Long,
    val path: String,
    val lenses: List<DeepTopicLens>,
)

internal class DeepTopicsCodeVisionSettings : CodeVisionGroupSettingProvider {
    override val groupId: String get() = DeepTopicsCodeVisionProvider.ID
    override val groupName: String get() = "Deep topics"
    override val description: String
        get() = "Shows the Deep topic each function, method, or type was classified into, once Deep topics were generated for its file."
}
