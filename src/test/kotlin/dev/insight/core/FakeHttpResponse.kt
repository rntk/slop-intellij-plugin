package dev.insight.core

import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Optional
import javax.net.ssl.SSLSession

internal fun fakeResponse(
    request: HttpRequest,
    status: Int = 200,
    body: String = "{}",
    headers: Map<String, List<String>> = emptyMap(),
): HttpResponse<String> =
    object : HttpResponse<String> {
        override fun statusCode() = status

        override fun request() = request

        override fun previousResponse() = Optional.empty<HttpResponse<String>>()

        override fun headers() = HttpHeaders.of(headers) { _, _ -> true }

        override fun body() = body

        override fun sslSession() = Optional.empty<SSLSession>()

        override fun uri() = request.uri()

        override fun version() = HttpClient.Version.HTTP_1_1
    }
