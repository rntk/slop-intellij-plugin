package dev.insight.core

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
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

class ApiTrafficLogTest {
    @get:Rule val folder = TemporaryFolder()

    private val request =
        HttpRequest
            .newBuilder(URI("http://localhost/v1/x"))
            .header("Authorization", "Bearer s3cret")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.noBody())
            .build()

    private fun response(
        status: Int,
        body: String,
        headers: Map<String, List<String>> = mapOf("Content-Type" to listOf("application/json")),
    ) = object : HttpResponse<String> {
        override fun statusCode() = status

        override fun request() = request

        override fun previousResponse() = Optional.empty<HttpResponse<String>>()

        override fun headers() = HttpHeaders.of(headers) { _, _ -> true }

        override fun body() = body

        override fun sslSession() = Optional.empty<SSLSession>()

        override fun uri() = request.uri()

        override fun version() = HttpClient.Version.HTTP_1_1
    }

    @Test fun `pairs requests with responses, persists them and reloads after restart`() {
        val file = folder.root.toPath().resolve("logs/llm.jsonl")
        val log = ApiTrafficLog("LLM", file)
        var notified = 0
        log.subscribe { notified++ }
        val first = log.begin(request, """{"q":1}""", 0)
        val second = log.begin(request, """{"q":2}""", 1)
        assertTrue(log.entries().all { it.pending })
        second.fail(IOException("refused"))
        first.respond(response(200, """{"a":1}"""))
        assertEquals(4, notified)

        val reloaded = ApiTrafficLog("LLM", file).entries()
        assertEquals(log.entries(), reloaded)
        val (ok, failed) = reloaded
        assertEquals("""{"q":1}""", ok.requestBody)
        assertEquals("""{"a":1}""", ok.responseBody)
        assertEquals(200, ok.status)
        assertEquals("IOException: refused", failed.error)
        assertEquals(1, failed.attempt)
        assertFalse(Files.readString(file).contains("s3cret"))
        // IDs continue after a restart so exported logs stay unambiguous.
        val restarted = ApiTrafficLog("LLM", file).apply { begin(request, "", 0) }
        assertEquals(3L, restarted.entries().last().id)
    }

    @Test fun `history is bounded in memory and on disk and can be cleared`() {
        val file = folder.root.toPath().resolve("d.jsonl")
        val log = ApiTrafficLog("Decisions", file, maxEntries = 3)
        repeat(10) { log.begin(request, "{\"n\":$it}", 0).respond(response(200, "{}")) }
        assertEquals(listOf("{\"n\":7}", "{\"n\":8}", "{\"n\":9}"), log.entries().map { it.requestBody })
        assertTrue(Files.readAllLines(file).size <= 6)
        assertEquals(log.entries().map { it.id }, ApiTrafficLog("Decisions", file, maxEntries = 3).entries().map { it.id })
        log.clear()
        assertTrue(log.entries().isEmpty())
        assertFalse(Files.exists(file))
    }

    @Test fun `recording preference applies to new calls on an existing log`() {
        val file = folder.root.toPath().resolve("llm.jsonl")
        var enabled = false
        val log = ApiTrafficLog("LLM", file, recordingEnabled = { enabled })

        assertNull(log.beginIfEnabled(request, "before opting in", 0))
        assertTrue(log.entries().isEmpty())
        assertFalse(Files.exists(file))

        enabled = true
        checkNotNull(log.beginIfEnabled(request, "recorded", 0)).respond(response(200, "{}"))
        enabled = false
        assertNull(log.beginIfEnabled(request, "after opting out", 0))

        assertEquals(listOf("recorded"), log.entries().map { it.requestBody })
        assertEquals(log.entries(), ApiTrafficLog("LLM", file).entries())
    }

    @Test fun `cleared pending calls cannot recreate history but new calls are persisted`() {
        val file = folder.root.toPath().resolve("llm.jsonl")
        val log = ApiTrafficLog("LLM", file, maxEntries = 2)
        val evicted = log.begin(request, "evicted", 0)
        val pendingResponse = log.begin(request, "pending response", 0)
        val pendingFailure = log.begin(request, "pending failure", 0)
        log.clear()

        evicted.respond(response(200, "{}"))
        pendingResponse.respond(response(200, "{}"))
        pendingFailure.fail(IOException("refused"))
        assertTrue(log.entries().isEmpty())
        assertFalse(Files.exists(file))
        assertTrue(ApiTrafficLog("LLM", file).entries().isEmpty())

        val fresh = log.begin(request, "fresh", 0)
        fresh.respond(response(200, "{}"))
        pendingResponse.respond(response(200, "{}"))
        assertEquals(listOf("fresh"), log.entries().map { it.requestBody })
        assertEquals(log.entries(), ApiTrafficLog("LLM", file).entries())
    }

    @Test fun `reads the file only on first use and compacts it without leaving a temp file`() {
        val file = folder.root.toPath().resolve("lazy.jsonl")
        val log = ApiTrafficLog("LLM", file, maxEntries = 2)
        // Written after construction: a lazily loaded log still sees it on first use.
        ApiTrafficLog("LLM", file, maxEntries = 2).begin(request, "earlier", 0).respond(response(200, "{}"))
        assertEquals(listOf("earlier"), log.entries().map { it.requestBody })

        repeat(5) { log.begin(request, "n$it", 0).respond(response(200, "{}")) }
        assertEquals(listOf("n3", "n4"), log.entries().map { it.requestBody })
        assertTrue(Files.readAllLines(file).size <= 4)
        assertFalse(Files.exists(file.resolveSibling("lazy.jsonl.tmp")))
        assertEquals(log.entries(), ApiTrafficLog("LLM", file, maxEntries = 2).entries())
    }

    @Test fun `reload retains newest requests when completions arrive out of order`() {
        val file = folder.root.toPath().resolve("llm.jsonl")
        val log = ApiTrafficLog("LLM", file, maxEntries = 2)
        val calls = (1..4).map { log.begin(request, "request $it", 0) }
        calls.reversed().forEach { it.respond(response(200, "{}")) }

        val reloaded = ApiTrafficLog("LLM", file, maxEntries = 2)
        assertEquals(listOf(3L, 4L), reloaded.entries().map { it.id })
        assertEquals(log.entries(), reloaded.entries())
        reloaded.begin(request, "next", 0)
        assertEquals(5L, reloaded.entries().last().id)
    }

    @Test fun `exports embed JSON bodies as JSON and keep other bodies as text`() {
        val log = ApiTrafficLog("LLM")
        log.begin(request, """{"messages":[]}""", 0).respond(response(500, "upstream down"))
        val exported = JsonParser.parseString(ApiTrafficLog.toPrettyJson(log.entries())).asJsonArray[0].asJsonObject
        assertTrue(exported.getAsJsonObject("request")["body"].isJsonObject)
        assertEquals("upstream down", exported.getAsJsonObject("response")["body"].asString)
        assertEquals(500, exported.getAsJsonObject("response")["status"].asInt)
        val text = ApiTrafficLog.toText(log.entries().single())
        assertTrue(text.contains("REQUEST POST http://localhost/v1/x"))
        assertTrue(text.contains("RESPONSE 500"))
        assertTrue(text.contains("Bearer <redacted>"))
    }

    @Test fun `redacts credentials without a scheme and in proxy and key headers`() {
        val credentials =
            HttpRequest
                .newBuilder(URI("http://localhost/v1/x"))
                .header("Authorization", "bare-s3cret")
                .header("Proxy-Authorization", "Basic cHJveHk=")
                .header("x-api-key", "sk-ant-s3cret")
                .header("api-key", "azure-s3cret")
                .header("x-goog-api-key", "AIza-s3cret")
                .header("Cookie", "session=cookie-s3cret")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build()
        val log = ApiTrafficLog("LLM")
        log.begin(credentials, "", 0)
        val headers =
            log
                .entries()
                .single()
                .requestHeaders
                .mapKeys { it.key.lowercase() }
        assertEquals("<redacted>", headers["authorization"])
        assertEquals("Basic <redacted>", headers["proxy-authorization"])
        assertEquals("<redacted>", headers["x-api-key"])
        assertEquals("<redacted>", headers["api-key"])
        assertEquals("<redacted>", headers["x-goog-api-key"])
        assertEquals("<redacted>", headers["cookie"])
        assertFalse(log.entries().toString().contains("s3cret"))
        assertFalse(log.entries().toString().contains("cHJveHk="))
    }

    @Test fun `redacts sensitive response headers while preserving benign ones`() {
        val log = ApiTrafficLog("LLM")
        log.begin(request, "", 0).respond(
            response(
                200,
                "{}",
                mapOf(
                    "Content-Type" to listOf("application/json"),
                    "X-Request-Id" to listOf("req-123"),
                    "Set-Cookie" to listOf("session=top-s3cret; HttpOnly"),
                    "Set-Cookie2" to listOf("sid=other-s3cret"),
                    "x-api-key" to listOf("resp-s3cret"),
                    "Authorization" to listOf("Bearer resp-token"),
                ),
            ),
        )
        val headers =
            log
                .entries()
                .single()
                .responseHeaders
                .mapKeys { it.key.lowercase() }
        assertEquals("application/json", headers["content-type"])
        assertEquals("req-123", headers["x-request-id"])
        assertEquals("<redacted>", headers["set-cookie"])
        assertEquals("<redacted>", headers["set-cookie2"])
        assertEquals("<redacted>", headers["x-api-key"])
        assertEquals("Bearer <redacted>", headers["authorization"])
        assertFalse(log.entries().toString().contains("s3cret"))
        assertFalse(log.entries().toString().contains("resp-token"))
    }

    @Test fun `strips query strings and user info from logged URLs`() {
        val file = folder.root.toPath().resolve("sanitized.jsonl")
        val log = ApiTrafficLog("LLM", file)
        val secretRequest =
            HttpRequest
                .newBuilder(URI("https://user:pass-s3cret@api.example.com:8443/v1/chat?key=AIzaSecret#frag"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build()
        val ipv6Request =
            HttpRequest
                .newBuilder(URI("http://user:s3cret@[::1]:8080/v1/models?token=abc"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build()

        log.begin(secretRequest, "{}", 0).respond(response(200, "{}"))
        log.begin(ipv6Request, "{}", 0).respond(response(200, "{}"))

        val (first, second) = log.entries()
        assertEquals("https://api.example.com:8443/v1/chat", first.url)
        assertEquals("http://[::1]:8080/v1/models", second.url)
        assertEquals(
            "http://llama_server:8080/v1/chat",
            ApiTrafficLog.sanitizeUrl(URI("http://user:pass-s3cret@llama_server:8080/v1/chat?token=abc")),
        )
        assertFalse(ApiTrafficLog.toText(first).contains("s3cret"))
        assertFalse(ApiTrafficLog.toText(first).contains("AIzaSecret"))
        val persisted = Files.readString(file)
        assertFalse(persisted.contains("s3cret"))
        assertFalse(persisted.contains("AIzaSecret"))
        assertFalse(persisted.contains("token=abc"))
    }

    @Test fun `clear propagates IOException and preserves in-memory entries when deletion fails`() {
        val blocked = folder.root.toPath().resolve("blocked")
        Files.createDirectories(blocked)
        Files.writeString(blocked.resolve("child.txt"), "keep")
        val log = ApiTrafficLog("LLM", blocked)
        log.begin(request, """{"q":1}""", 0)
        var notified = 0
        log.subscribe { notified++ }

        assertThrows(IOException::class.java) { log.clear() }
        assertEquals(1, log.entries().size)
        assertEquals("""{"q":1}""", log.entries().single().requestBody)
        assertTrue(Files.exists(blocked.resolve("child.txt")))
        assertEquals(0, notified)
    }

    @Test fun `entries returns immutable snapshots isolated from subsequent mutations`() {
        val log = ApiTrafficLog("LLM")
        val initial = log.entries()
        val call = log.begin(request, """{"q":1}""", 0)
        val pendingSnapshot = log.entries()
        call.respond(response(200, """{"a":1}"""))
        val completedSnapshot = log.entries()
        log.clear()

        assertTrue(initial.isEmpty())
        assertTrue(pendingSnapshot.single().pending)
        assertFalse(completedSnapshot.single().pending)
        assertEquals(200, completedSnapshot.single().status)
        assertTrue(log.entries().isEmpty())
    }

    @Test fun `concurrent completions of pre-clear calls do not recreate cleared history`() {
        val file = folder.root.toPath().resolve("concurrent.jsonl")
        val callCount = 8
        val pool = Executors.newFixedThreadPool(callCount + 1)
        try {
            repeat(25) {
                val log = ApiTrafficLog("LLM", file)
                val calls = (1..callCount).map { n -> log.begin(request, """{"n":$n}""", 0) }
                val ready = CountDownLatch(calls.size + 1)
                val go = CountDownLatch(1)
                val futures =
                    calls.map { call ->
                        pool.submit {
                            ready.countDown()
                            go.await()
                            call.respond(response(200, "{}"))
                        }
                    }
                val clearFuture =
                    pool.submit {
                        ready.countDown()
                        go.await()
                        log.clear()
                    }
                assertTrue(ready.await(5, TimeUnit.SECONDS))
                go.countDown()
                clearFuture.get(5, TimeUnit.SECONDS)
                futures.forEach { it.get(5, TimeUnit.SECONDS) }

                assertTrue(log.entries().isEmpty())
                assertFalse(Files.exists(file))
                assertTrue(ApiTrafficLog("LLM", file).entries().isEmpty())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun `preload loads persisted history into memory before entries is read`() {
        val file = folder.root.toPath().resolve("logs/preload.jsonl")
        val writer = ApiTrafficLog("LLM", file)
        writer.begin(request, """{"q":1}""", 0).respond(response(200, """{"a":1}"""))

        val reader = ApiTrafficLog("LLM", file)
        reader.preload()
        Files.delete(file)

        val entries = reader.entries()
        assertEquals(1, entries.size)
        assertEquals("""{"q":1}""", entries.single().requestBody)
        assertEquals("""{"a":1}""", entries.single().responseBody)
    }
}
