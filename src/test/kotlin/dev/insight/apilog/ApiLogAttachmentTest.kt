package dev.insight.apilog

import dev.insight.core.ApiTrafficLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.Optional
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSession

class ApiLogAttachmentTest {
    @get:Rule val folder = TemporaryFolder()

    private val request =
        HttpRequest
            .newBuilder(URI("http://localhost/v1/x"))
            .POST(HttpRequest.BodyPublishers.noBody())
            .build()

    private fun response() =
        object : HttpResponse<String> {
            override fun statusCode() = 200

            override fun request() = request

            override fun previousResponse() = Optional.empty<HttpResponse<String>>()

            override fun headers() = HttpHeaders.of(emptyMap()) { _, _ -> true }

            override fun body() = "{}"

            override fun sslSession() = Optional.empty<SSLSession>()

            override fun uri() = request.uri()

            override fun version() = HttpClient.Version.HTTP_1_1
        }

    @Test fun `disposing before attach does not resolve or load the log`() {
        val attachment = ApiLogAttachment {}
        attachment.dispose()
        var resolved = false
        val result =
            attachment.attach {
                resolved = true
                error("should not be called")
            }
        assertNull(result)
        assertFalse(resolved)
        assertTrue(attachment.isDisposed)
    }

    @Test fun `disposing while resolving the log skips subscription and preload`() {
        val file = folder.root.toPath().resolve("resolving.jsonl")
        val log = ApiTrafficLog("LLM", file, releaseExecutor = { it.run() }, recordingEnabled = { true })
        log.begin(request, "persisted", 0).respond(response())

        val attachment = ApiLogAttachment {}
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val future =
                pool.submit<ApiTrafficLog?> {
                    attachment.attach {
                        entered.countDown()
                        assertTrue(proceed.await(5, TimeUnit.SECONDS))
                        log
                    }
                }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            attachment.dispose()
            proceed.countDown()
            assertNull(future.get(5, TimeUnit.SECONDS))

            Files.delete(file)
            assertTrue(log.entries().isEmpty())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun `disposing concurrently with attach releases any loaded history`() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            repeat(100) { index ->
                val file = folder.root.toPath().resolve("race-$index.jsonl")
                val log = ApiTrafficLog("LLM", file, releaseExecutor = { it.run() }, recordingEnabled = { true })
                log.begin(request, "entry", 0).respond(response())

                val attachment = ApiLogAttachment {}
                val go = CountDownLatch(1)
                val future =
                    pool.submit<ApiTrafficLog?> {
                        go.await()
                        attachment.attach { log }
                    }
                go.countDown()
                attachment.dispose()
                future.get(5, TimeUnit.SECONDS)

                Files.delete(file)
                assertTrue("Iteration $index left history loaded after dispose", log.entries().isEmpty())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun `another attachment closing before UI attaches does not drop preloaded history`() {
        val file = folder.root.toPath().resolve("shared.jsonl")
        val log = ApiTrafficLog("LLM", file, releaseExecutor = { it.run() }, recordingEnabled = { true })
        log.begin(request, "kept", 0).respond(response())

        val first = ApiLogAttachment {}
        val second = ApiLogAttachment {}
        assertSame(log, first.attach { log })
        assertSame(log, second.attach { log })

        first.dispose()
        Files.delete(file)
        assertEquals(listOf("kept"), log.entries().map { it.requestBody })

        second.dispose()
        assertTrue(log.entries().isEmpty())
    }
}
