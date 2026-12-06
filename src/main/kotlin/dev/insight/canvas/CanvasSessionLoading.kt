package dev.insight.canvas

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Sequences restore operations so they cannot publish sources from an exploration that refresh has replaced. */
internal class CanvasSessionLoading(
    private val model: CanvasSessionModel,
    private val controller: CanvasSessionController,
    private val presentation: CanvasSessionPresentation,
    private val directory: Boolean,
    private val chunkSize: Int,
    private val save: () -> Unit,
) {
    private val restoreLock = Mutex()

    suspend fun load(
        onDirectory: () -> Unit,
        onCard: (Int, Int) -> Unit,
        onFile: (Int, Int) -> Unit,
    ): CanvasSource =
        restoreLock.withLock {
            val root = controller.loadRoot()
            val initializeDirectory = directory && !model.session.directoryInitialized
            if (initializeDirectory) {
                onDirectory()
                controller.initializeDirectory(chunkSize, onFile)
            }
            presentation.initialize(includeAll = initializeDirectory)
            if (!initializeDirectory && model.cards.size > 1) {
                controller.restore(presentation.loadedIds.toSet(), onCard)
            }
            if (initializeDirectory || model.session.pendingFiles.isNotEmpty()) save()
            root
        }

    suspend fun refresh(onCard: (Int, Int) -> Unit) {
        restoreLock.withLock { controller.refresh(presentation.loadedIds.toSet(), onCard) }
    }

    suspend fun loadMore(
        branchParentId: String?,
        onCard: (Int, Int) -> Unit,
        onFile: (Int, Int) -> Unit,
        mount: (List<CanvasCard>) -> Unit,
    ): String? =
        restoreLock.withLock {
            val deferred = presentation.nextChunk(branchParentId)
            if (deferred.isNotEmpty()) {
                controller.restoreCards(deferred, onCard)
                mount(presentation.accept(deferred))
            }
            val left = chunkSize - deferred.size
            if (left <= 0) return@withLock null
            if (directory &&
                controller.pendingDirectoryCount > 0 &&
                (branchParentId == null || branchParentId == CANVAS_ROOT)
            ) {
                controller.loadMoreDirectoryFiles(left, onFile)
                save()
                return@withLock null
            }
            if (controller.pendingLinkedFiles.isEmpty()) return@withLock null
            val result = controller.loadMorePendingFiles(left, branchParentId, presentation.loadedIds.toSet(), onFile)
            save()
            formatPendingLoadNotice(result)
        }

    suspend fun loadChain(
        cardId: String,
        onStart: (CanvasCard) -> Unit,
        onCard: (Int, Int) -> Unit,
        mount: (List<CanvasCard>) -> Unit,
    ) {
        restoreLock.withLock {
            val chain = presentation.unloadedChain(cardId)
            if (chain.isEmpty()) return
            onStart(chain.last())
            controller.restoreCards(chain, onCard)
            mount(presentation.accept(chain))
        }
    }

    fun deferredBranches(): List<CanvasDeferredBranch> {
        val loaded = presentation.loadedIds
        return deferredBranches(model.cards, loaded, controller.pendingLinkedByParent(loaded), controller.pendingDirectoryCount)
    }
}
