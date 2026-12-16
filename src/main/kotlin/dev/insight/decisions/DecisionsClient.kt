package dev.insight.decisions

import dev.insight.core.ApiRequestLimits
import dev.insight.core.ApiTrafficLog
import dev.insight.core.http.JsonPostTransport
import dev.insight.core.http.RetryPolicy
import dev.insight.core.http.Transports
import dev.insight.core.http.apiUri
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.time.Duration

/** Default Decisions server address for the plugin settings: a local server. */
const val DEFAULT_DECISIONS_URL = "http://localhost:18989"

internal const val GOOGLE_DECISIONS_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/decisions"

/** HTTP failure. Inspect body explicitly for API validation details; messages omit sensitive content. */
class DecisionApiException(
    val statusCode: Int,
    val responseBody: String,
    val retryAfter: String?,
) : IOException("Decisions API returned HTTP $statusCode")

/** Local request limit failure that requires smaller input or a settings change. */
class DecisionContextLimitException(
    message: String,
) : IOException(message)

/**
 * Reusable client for TypeSafe System One and Google Decisions.
 * Calls suspend without blocking the EDT; cancellation cancels the in-flight HTTP future.
 * Supply credentials at construction time from the caller's credential store.
 * [baseUrl] is the System One server address, or an explicit Google Decisions endpoint override.
 * The default HTTP transport is shared. A supplied transport remains caller-owned.
 * When [traffic] is set, every HTTP attempt is recorded there with its raw request and response.
 */
class DecisionsClient(
    private val apiKey: String,
    baseUrl: String? = null,
    private val requestTimeout: Duration = Duration.ofSeconds(600),
    private val maxRetries: Int = 6,
    private val httpClient: HttpClient = Transports.shared(),
    private val traffic: ApiTrafficLog? = null,
    private val contextWindowTokens: Int = 0,
    backend: DecisionBackend = DecisionBackend.SYSTEM_ONE,
) {
    private val googleModel = backend.googleModel
    private val endpoint =
        if (googleModel == null) {
            apiUri(baseUrl ?: "https://api.typesafe.ai", "/systemone")
        } else {
            URI(baseUrl ?: GOOGLE_DECISIONS_ENDPOINT)
        }

    init {
        require(apiKey.isNotBlank() && '\r' !in apiKey && '\n' !in apiKey) { "A valid API key is required" }
        require(
            endpoint.scheme in setOf("http", "https") &&
                endpoint.host != null &&
                endpoint.userInfo == null &&
                endpoint.query == null &&
                endpoint.fragment == null,
        ) { "Endpoint must be an HTTP(S) URI" }
        require(googleModel == null || endpoint.scheme == "https" || endpoint.host in setOf("localhost", "127.0.0.1", "[::1]")) {
            "Google Decisions requires HTTPS or localhost"
        }
        require(!requestTimeout.isNegative && !requestTimeout.isZero) { "Request timeout must be positive" }
        require(contextWindowTokens >= 0) { "Context window must not be negative" }
        require(maxRetries in 0..100) { "Max retries must be between 0 and 100" }
        require(httpClient.followRedirects() == HttpClient.Redirect.NEVER) { "Transport must disable redirects" }
    }

    /** One answer per question ID. Retries transient HTTP, transport, and invalid-response failures. */
    suspend fun evaluate(request: DecisionRequest): DecisionResponse {
        // Google only accepts ASCII letters, digits, hyphen, and underscore in question IDs.
        val wireIds =
            if (googleModel == null) {
                emptyMap()
            } else {
                request.questions.keys.withIndex().associate { (index, id) ->
                    require(id.isNotBlank()) { "Question IDs must not be blank" }
                    id to "q$index"
                }
            }
        val wireQuestions =
            if (googleModel == null) request.questions else request.questions.mapKeys { (id, _) -> wireIds.getValue(id) }
        val body = DecisionJson.encode(request.copy(questions = wireQuestions), googleModel)
        if (contextWindowTokens > 0 && body.length.toLong() > contextWindowTokens.toLong() * 4) {
            throw DecisionContextLimitException(
                "Estimated Decisions request exceeds the configured context window ($contextWindowTokens tokens). Increase the context window in Insight Chat settings or reduce the input.",
            )
        }
        // Snapshot the schema so caller mutation during suspension cannot alter response validation.
        val questions =
            wireQuestions.mapValues { (_, question) ->
                when (question) {
                    is DecisionQuestion.Noul -> question.copy(criteria = question.criteria?.toMap())
                    is DecisionQuestion.Choice -> question.copy(criteria = question.criteria.toMap())
                    is DecisionQuestion.Score -> question.copy(criteria = question.criteria.toList())
                }
            }
        val response = transport.post(body, { DecisionJson.decode(it, questions, googleModel) }) { it is DecisionProtocolException }
        if (googleModel == null) return response
        return response.copy(answers = wireIds.mapValues { (_, wireId) -> response.answers.getValue(wireId) })
    }

    private val transport =
        JsonPostTransport(
            endpoint,
            if (googleModel == null) mapOf("Authorization" to "Bearer $apiKey") else mapOf("x-goog-api-key" to apiKey),
            requestTimeout,
            httpClient,
            ApiRequestLimits.decisions,
            RetryPolicy(maxRetries, 500, retryAfterIsMinimum = false),
            traffic,
            ::DecisionApiException,
        )
}
