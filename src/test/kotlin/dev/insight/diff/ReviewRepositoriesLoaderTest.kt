package dev.insight.diff

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ReviewRepositoriesLoaderTest {
    // Unconfined: discovery ends inside the call that completes its result.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val discoveries = mutableListOf<CompletableDeferred<List<ReviewRepository>>>()
    private val found = mutableListOf<List<ReviewRepository>>()
    private val errors = mutableListOf<String>()
    private val loader =
        ReviewRepositoriesLoader(
            scope,
            { CompletableDeferred<List<ReviewRepository>>().also(discoveries::add).await() },
            { found += it },
            { errors += it },
        )

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun `a newer discovery replaces the older one silently`() {
        val repositories = listOf(ReviewRepository("/repo", listOf("HEAD")))
        loader.load()
        loader.load()
        discoveries[0].complete(emptyList())
        discoveries[1].complete(repositories)
        assertEquals(listOf(repositories), found)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `a failed or cancelled discovery says so`() {
        loader.load()
        discoveries[0].completeExceptionally(IOException("disk"))
        // As when the user stops the background progress.
        loader.load()
        discoveries[1].completeExceptionally(CancellationException("stopped"))
        assertEquals(listOf("disk", "Repository discovery cancelled. Refresh to retry."), errors)
        assertTrue(found.isEmpty())
    }

    @Test
    fun `nothing shows once the scope is cancelled`() {
        loader.load()
        scope.cancel()
        assertTrue(found.isEmpty())
        assertTrue(errors.isEmpty())
    }
}
