package dev.insight.review

import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.concurrency.AppExecutorUtil
import dev.insight.InsightBundle
import dev.insight.agent.SourceSide
import dev.insight.agent.findSourceFile
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.ContextScopeKind
import dev.insight.context.capturedSourcePick
import dev.insight.context.installContextKeys
import dev.insight.context.prepareContextPicker
import dev.insight.context.reviewDiffPick
import dev.insight.core.openInTextEditor
import dev.insight.diff.REVIEW_CONTEXT_FILES
import dev.insight.diff.ReviewFile
import java.awt.Component
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.InputEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.Callable
import javax.swing.JComponent
import javax.swing.SwingUtilities

private class VerifiedText(
    val document: Document,
    val stamp: Long,
    val matches: Boolean,
)

/** Coordinates in captured source, never in a rendered patch or a unified diff document. */
internal data class ReviewCodeLocation(
    val path: String,
    val source: SourceFullText,
    val line: Int,
    val column: Int,
    val absolutePath: String? = null,
    val side: SourceSide = SourceSide.CURRENT,
    val reviewFile: ReviewFile? = null,
) {
    constructor(
        path: String,
        text: String,
        line: Int,
        column: Int,
        absolutePath: String? = null,
        side: SourceSide = SourceSide.CURRENT,
        reviewFile: ReviewFile? = null,
    ) : this(path, SourceFullText.of(text), line, column, absolutePath, side, reviewFile)

    /** The whole file's captured text, or null when it is no longer available. May read from disk, so keep it off the EDT. */
    val text: String? get() = source.read()

    private val normalizedText: String? by lazy(LazyThreadSafetyMode.PUBLICATION) { text?.let(StringUtil::convertLineSeparators) }

    /** Whether this points into the version of [file] whose text [fileText] reads; the texts are read only when they must be compared. */
    fun isIn(
        file: ReviewSource,
        fileText: () -> String? = { file.text },
    ): Boolean =
        source.isOf(file) ?: fileText()?.let { StringUtil.convertLineSeparators(it) == normalizedText } ?: false

    @Volatile private var verified: VerifiedText? = null

    private fun matches(document: Document): Boolean {
        val stamp = document.modificationStamp
        verified?.takeIf { it.document === document && it.stamp == stamp }?.let { return it.matches }
        val text = normalizedText
        val matches = text != null && document.textLength == text.length && document.immutableCharSequence.contentEquals(text)
        verified = VerifiedText(document, stamp, matches)
        return matches
    }

    /**
     * Presentation check for action updates. Caller holds read access. It never loads a document: it only looks at a
     * document that is already cached, and compares its text once per modification stamp. A file that is not loaded only has
     * to exist. [resolve] makes the exact decision before anything is opened.
     */
    fun mayResolve(project: Project): Boolean {
        if (project.isDisposed || line < 1 || column < 0) return false
        val file = findSourceFile(project, path, absolutePath) ?: return false
        val document = FileDocumentManager.getInstance().getCachedDocument(file) ?: return true
        if (!matches(document)) return false
        val row = line - 1
        return row in 0 until document.lineCount && document.getLineStartOffset(row) + column < document.getLineEndOffset(row)
    }

    /** Exact check. Caller holds read access. Unsaved changes count as changes too. */
    fun resolve(project: Project): Pair<VirtualFile, Int>? {
        if (project.isDisposed || line < 1 || column < 0) return null
        val file = findSourceFile(project, path, absolutePath) ?: return null
        val document = FileDocumentManager.getInstance().getDocument(file) ?: return null
        if (!matches(document)) return null
        val row = line - 1
        if (row !in 0 until document.lineCount) return null
        val offset = document.getLineStartOffset(row) + column
        if (offset >= document.getLineEndOffset(row)) return null
        return file to offset
    }
}

internal object ReviewCodeNavigation {
    private val installed = Key.create<Boolean>("insight.review.navigation.installed")
    private val contextProvider = Key.create<(ReviewCodeLocation) -> ContextData>("insight.review.navigation.context")

    fun useContext(
        component: JComponent,
        provider: (ReviewCodeLocation) -> ContextData,
    ) {
        component.putClientProperty(contextProvider, provider)
    }

    fun inheritContext(
        component: JComponent,
        parent: Component,
    ) {
        contextFor(parent)?.let { useContext(component, it) }
    }

    fun reviewContext(
        component: Component,
        location: ReviewCodeLocation,
    ): ContextData =
        (contextFor(component)?.invoke(location) ?: ContextData()).also { data ->
            location.reviewFile?.let { data.put(ContextKeys.REVIEW_FILE, it) }
        }

    @Suppress("UNCHECKED_CAST")
    private fun contextFor(component: Component): ((ReviewCodeLocation) -> ContextData)? =
        generateSequence(component) { it.parent }.firstNotNullOfOrNull {
            (it as? JComponent)?.getClientProperty(contextProvider) as? ((ReviewCodeLocation) -> ContextData)
        }

    /** The picker's scopes at [location]; null when its captured text is no longer available. May read it from disk. */
    internal fun buildContextPick(
        project: Project,
        location: ReviewCodeLocation,
        data: ContextData,
        selection: IntRange? = null,
    ): ContextPick? {
        val reviewFile = data[ContextKeys.REVIEW_FILE] ?: location.reviewFile
        if (reviewFile != null) {
            return reviewDiffPick(
                project,
                ContextOrigin.OTHER,
                reviewFile,
                location.line,
                location.side,
                data[REVIEW_CONTEXT_FILES],
                data,
                selection,
            )
        }
        val text = location.text ?: return null
        val source =
            capturedSourcePick(
                project,
                ContextOrigin.OTHER,
                location.path,
                location.absolutePath,
                text,
                location.line,
                data,
            )
        val scopes = source.candidates.map { it.copy(side = location.side) }.toMutableList()
        selection?.let { lines ->
            val selectedText =
                text
                    .lineSequence()
                    .drop(
                        lines.first - 1,
                    ).take(lines.last - lines.first + 1)
                    .joinToString("\n")
            scopes.add(
                0,
                CodeContext(
                    ContextScopeKind.SELECTION,
                    "Selection",
                    location.path,
                    location.absolutePath,
                    lines,
                    location.side,
                    selectedText,
                ),
            )
        }
        return ContextPick(source.origin, scopes, source.data)
    }

    /** Opens the Context picker for [target] over [owner] at [point] (in [owner]'s coordinates); nothing without a target. */
    internal fun pick(
        project: Project,
        target: ReviewCodeLocation?,
        owner: JComponent,
        point: Point,
        selection: IntRange? = null,
    ) {
        val location = target ?: return
        val data = reviewContext(owner, location)
        prepareContextPicker(project, owner, RelativePoint(owner, point)) {
            buildContextPick(project, location, data, selection)
        }
    }

    /**
     * Shows the navigation menu of [target] over [component] at [point] (in [component]'s coordinates): Context…, then Go to
     * declaration and Find usages, then [more] items.
     */
    internal fun showMenu(
        project: Project,
        target: ReviewCodeLocation,
        component: JComponent,
        point: Point,
        selection: IntRange? = null,
        more: DefaultActionGroup.() -> Unit = {},
    ) {
        val group = DefaultActionGroup(pickerAction(project, target, component, point, selection))
        group.addSeparator()
        group.addAll(actions(project) { target })
        group.more()
        ActionManager
            .getInstance()
            .createActionPopupMenu("InsightReviewNavigation", group)
            .component
            .show(component, point.x, point.y)
    }

    private fun pickerAction(
        project: Project,
        target: ReviewCodeLocation?,
        owner: JComponent,
        point: Point,
        selection: IntRange? = null,
    ): AnAction =
        object : DumbAwareAction(InsightBundle.message("action.Insight.PickContext.text")) {
            override fun actionPerformed(e: AnActionEvent) = pick(project, target, owner, point, selection)

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = target != null
            }

            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        }

    fun actions(
        project: Project?,
        location: (AnActionEvent) -> ReviewCodeLocation?,
    ): List<AnAction> {
        // Share the cheap availability check across the two actions during each popup update.
        val available = Key.create<Boolean>("insight.review.navigation.available")
        return listOf(
            IdeActions.ACTION_GOTO_DECLARATION to InsightBundle.message("action.inline.goto.declaration"),
            IdeActions.ACTION_FIND_USAGES to InsightBundle.message("action.inline.find.usages"),
        ).map { (id, title) ->
            object : AnAction(title, InsightBundle.message("action.inline.project.source.description"), null) {
                override fun getActionUpdateThread() = ActionUpdateThread.BGT

                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = project != null &&
                        !project.isDisposed &&
                        ActionManager.getInstance().getAction(id) != null &&
                        e.updateSession.sharedData(available) {
                            val captured = e.updateSession.compute(this, "reviewLocation", ActionUpdateThread.EDT) { location(e) }
                            captured?.mayResolve(project) == true
                        }
                }

                override fun actionPerformed(e: AnActionEvent) {
                    if (project == null || project.isDisposed) return
                    val captured = location(e) ?: return
                    val action = ActionManager.getInstance().getAction(id) ?: return
                    val inputEvent = e.inputEvent
                    // The exact whole-file comparison may load and scan a large document, so keep it off the EDT. The
                    // result is discarded and recomputed if a write lands before it reaches the UI thread.
                    ReadAction
                        .nonBlocking(Callable<Pair<VirtualFile, Int>?> { captured.resolve(project) })
                        .expireWith(dev.insight.ui.projectDisposable(project))
                        .finishOnUiThread(ModalityState.defaultModalityState()) { target ->
                            if (target != null) open(project, target.first, target.second, action, inputEvent)
                        }.submit(AppExecutorUtil.getAppExecutorService())
                }

                private fun open(
                    project: Project,
                    file: VirtualFile,
                    offset: Int,
                    action: AnAction,
                    inputEvent: InputEvent?,
                ) {
                    if (project.isDisposed) return
                    val editor = OpenFileDescriptor(project, file, offset).openInTextEditor(focus = true) as? EditorEx ?: return
                    editor.caretModel.moveToOffset(offset)
                    editor.selectionModel.removeSelection()
                    val event =
                        AnActionEvent.createEvent(
                            action,
                            editor.dataContext,
                            null,
                            "InsightReviewNavigation",
                            ActionUiKind.POPUP,
                            inputEvent,
                        )
                    ActionUtil.performAction(action, event)
                }
            }
        }
    }

    /**
     * Menu and Context picker for the code under the pointer in [component]. With [keys], the menu key and Shift+F10 show the
     * same menu, and the Context picker's shortcut opens its picker, at the pointer's last position in [component] while it
     * has focus; clicking it then takes focus unless an ancestor already holds it. Hosts that hold focus themselves and map
     * keys to locations of their own pass `keys = false`, and call [showMenu] and [pick].
     */
    fun install(
        component: JComponent,
        project: Project?,
        location: (Point) -> ReviewCodeLocation?,
    ) = install(component, project, location, keys = true)

    fun install(
        component: JComponent,
        project: Project?,
        location: (Point) -> ReviewCodeLocation?,
        keys: Boolean,
        /** The lines of [ReviewCodeLocation] to offer as the selection, such as the declaration the pointer is in; none by default. */
        selection: (ReviewCodeLocation) -> IntRange? = { null },
    ) {
        if (project == null) return
        var pointer: Point? = null
        component.addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    pointer = e.point
                    if (!e.isPopupTrigger && keys && SwingUtilities.isLeftMouseButton(e)) focus()
                    popup(e)
                }

                override fun mouseReleased(e: MouseEvent) = popup(e)

                override fun mouseEntered(e: MouseEvent) {
                    pointer = e.point
                }

                private fun focus() {
                    if (!component.isFocusable || component.isFocusOwner) return
                    val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                    // A host canvas that holds focus keeps its own keys.
                    if (owner != null && SwingUtilities.isDescendingFrom(component, owner)) return
                    component.requestFocusInWindow()
                }

                private fun popup(e: MouseEvent) {
                    if (!e.isPopupTrigger) return
                    val target = location(e.point) ?: return
                    showMenu(project, target, component, e.point, selection(target))
                    e.consume()
                }
            },
        )
        if (!keys) return
        component.addMouseMotionListener(
            object : MouseAdapter() {
                override fun mouseMoved(e: MouseEvent) {
                    pointer = e.point
                }
            },
        )

        fun targetAt(at: RelativePoint): Pair<ReviewCodeLocation, Point>? {
            val point = pointer ?: at.getPoint(component)
            return location(point)?.let { it to point }
        }
        installContextKeys(
            component,
            focusedBounds = { pointer?.let { Rectangle(it.x, it.y, 0, 0) } },
            showMenu = { at -> targetAt(at)?.let { (target, point) -> showMenu(project, target, component, point, selection(target)) } },
            showPicker = { at -> targetAt(at)?.let { (target, point) -> pick(project, target, component, point, selection(target)) } },
        )
    }

    /** Keep native selection/copy actions alongside navigation in embedded snapshot editors. */
    fun install(
        editor: EditorEx,
        project: Project?,
        location: (Int, Int) -> ReviewCodeLocation?,
    ) {
        if (project == null || editor.getUserData(installed) == true) return
        editor.putUserData(installed, true)

        fun lineOf(offset: Int) = editor.document.getLineNumber(offset)

        fun selectionLines(): IntRange? =
            editor.selectionModel.takeIf { it.hasSelection() }?.let { selected ->
                val lines =
                    selectedDocumentLines(
                        selected.selectionStart,
                        selected.selectionEnd,
                        ::lineOf,
                        editor.document::getLineStartOffset,
                    )
                sourceLines(lines, location)
            }

        fun locationAtOffset(offset: Int): ReviewCodeLocation? {
            val line = lineOf(offset)
            return if (line in
                0 until editor.document.lineCount
            ) {
                location(line, offset - editor.document.getLineStartOffset(line))
            } else {
                null
            }
        }

        fun showEditorMenu(
            target: ReviewCodeLocation?,
            point: Point,
        ) {
            val group = DefaultActionGroup()
            group.add(pickerAction(project, target, editor.contentComponent, point, selectionLines()))
            group.addSeparator()
            group.addAll(actions(project) { target })
            group.addSeparator()
            (ActionManager.getInstance().getAction(editor.contextMenuGroupId ?: "EditorPopupMenu") as? ActionGroup)?.let(group::add)
            ActionManager
                .getInstance()
                .createActionPopupMenu("InsightReviewNavigation", group)
                .component
                .show(editor.contentComponent, point.x, point.y)
        }
        editor.installPopupHandler { event ->
            val point = editor.xyToLogicalPosition(event.mouseEvent.point)
            val offset = editor.logicalPositionToOffset(point)
            val target =
                if (point.line in 0 until editor.document.lineCount) {
                    location(point.line, offset - editor.document.getLineStartOffset(point.line))
                } else {
                    null
                }
            showEditorMenu(target, event.mouseEvent.point)
            true
        }

        // The caret stands for the pointer when the keyboard asks: the menu key and Alt+Shift+K work on a viewer with no file.
        fun caretPoint(): Point = editor.visualPositionToXY(editor.caretModel.visualPosition)
        installContextKeys(
            editor.contentComponent,
            focusedBounds = { caretPoint().let { Rectangle(it.x, it.y, 0, editor.lineHeight) } },
            showMenu = { at -> showEditorMenu(locationAtOffset(editor.caretModel.offset), at.getPoint(editor.contentComponent)) },
            showPicker = { at ->
                pick(
                    project,
                    locationAtOffset(editor.caretModel.offset),
                    editor.contentComponent,
                    at.getPoint(editor.contentComponent),
                    selectionLines(),
                )
            },
        )
    }

    /**
     * The first and last document line a selection from offset [start] to [end] covers; one ending at a line's start leaves
     * that line out.
     */
    internal fun selectedDocumentLines(
        start: Int,
        end: Int,
        lineOf: (Int) -> Int,
        lineStart: (Int) -> Int,
    ): IntRange {
        val first = lineOf(start)
        val endLine = lineOf(end)
        val last = if (end > start && lineStart(endLine) == end) maxOf(first, endLine - 1) else endLine
        return first..last
    }

    /** The source lines shown on document lines [lines]; null unless both its ends show source of one file. */
    internal fun sourceLines(
        lines: IntRange,
        location: (Int, Int) -> ReviewCodeLocation?,
    ): IntRange? {
        val start = location(lines.first, 0)
        val end = location(lines.last, 0)
        return if (start != null && end != null && start.path == end.path) start.line..end.line else null
    }

    /** Character under a painted glyph, accounting for the four spaces used to display each tab. */
    fun columnAt(
        text: String,
        x: Int,
        width: (String) -> Int,
    ): Int? {
        if (x < 0) return null
        val painted = StringBuilder()
        for (column in text.indices) {
            painted.append(if (text[column] == '\t') "    " else text[column].toString())
            if (x < width(painted.toString())) return column
        }
        return null
    }
}
