package dev.insight.testing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** Default bound for a test's coroutine body; a hung suspension fails the test instead of the whole build. */
const val DEFAULT_TEST_TIMEOUT_MS = 60_000L

/** [runBlocking] in [context] with [block] bounded by [timeoutMillis]; a timeout fails with `TimeoutCancellationException`. */
fun <T> runBlockingWithTimeout(
    context: CoroutineContext = EmptyCoroutineContext,
    timeoutMillis: Long = DEFAULT_TEST_TIMEOUT_MS,
    block: suspend CoroutineScope.() -> T,
): T = runBlocking(context) { withTimeout(timeoutMillis) { block() } }
