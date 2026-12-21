/**
 * Copyright 2026 Vyacheslav Lukianov (https://github.com/penemue)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.github.penemue.slackleanmcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration as JavaDuration
import java.util.concurrent.CompletionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * An exception whose message is suitable for display to the user.
 */
internal open class SlackException(message: String) : Exception(message)
private class SlackAuthenticationException(message: String) : SlackException(message)

/**
 * Raised by background calls when no session is cached, so the caller skips the tick instead of opening a sign-in window.
 */
internal class SlackCredentialsUnavailable(message: String) : IllegalStateException(message)

private const val MAX_RATE_LIMIT_RETRIES = 3

/**
 * Longest sleep a single tool call may spend waiting out a rate limit before reporting it instead.
 * Slack tiers reset after tens of seconds, so sleeping longer would exceed the MCP client timeout.
 */
private val MAX_RATE_LIMIT_WAIT = 10.seconds
private val DEFAULT_RATE_LIMIT_DELAY = 5.seconds
private val MIN_RATE_LIMIT_DELAY = 1.seconds
private val MAX_RATE_LIMIT_DELAY = 60.seconds

private const val HEADER_AUTHORIZATION = "Authorization"
private const val AUTHORIZATION_SCHEME = "Bearer "
private const val HEADER_COOKIE = "Cookie"
private const val HEADER_USER_AGENT = "User-Agent"
private const val HEADER_RETRY_AFTER = "Retry-After"

private const val USER_AGENT =
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"

/**
 * Browser-like headers Slack expects from a signed-in web client session.
 */
private val BROWSER_HEADERS: List<Pair<String, String>> = listOf(
    "sec-ch-ua" to "\"Google Chrome\";v=\"159\", \"Not/A)Brand\";v=\"8\", \"Chromium\";v=\"159\"",
    "sec-ch-ua-mobile" to "?0",
    "Sec-Fetch-Dest" to "empty",
    "Sec-Fetch-Mode" to "cors",
    "Sec-Fetch-Site" to "same-origin",
    "Accept" to "*/*",
    "Accept-Language" to "en-US,en;q=0.9",
    "Origin" to "https://app.slack.com",
    "Referer" to "https://app.slack.com/",
    "Content-Type" to "application/x-www-form-urlencoded",
)

private const val JSON_KEY_ERROR = "error"
private const val JSON_KEY_OK = "ok"
private const val JSON_KEY_RETRY_AFTER = "retry_after"

private const val SLACK_ERROR_RATE_LIMITED = "ratelimited"
private const val SLACK_ERROR_INVALID_AUTH = "invalid_auth"
private const val SLACK_ERROR_NOT_AUTHED = "not_authed"

private const val HTTP_FORBIDDEN = 403
private const val HTTP_TOO_MANY_REQUESTS = 429

private fun JsonObject.stringOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content

/**
 * Explains that Slack already rejected the method and that retrying sooner is guaranteed to fail too.
 */
private fun rateLimitMessage(method: String, wait: Duration): String =
    "Slack $method: rate limited, next attempt allowed in ${rateLimitWaitSeconds(wait)}s; do not retry sooner"



/**
 * Slack marks success with `"ok": true`; a missing or non-boolean flag is treated as a failure.
 */
internal fun isSlackSuccess(json: JsonObject): Boolean {
    val ok = json[JSON_KEY_OK] as? JsonPrimitive ?: return false
    return !ok.isString && ok.booleanOrNull == true
}

internal fun rateLimitDelayDuration(retryAfter: String?, json: JsonObject): Duration {
    val seconds = retryAfter?.trim()?.toLongOrNull()
        ?: json.stringOrNull(JSON_KEY_RETRY_AFTER)?.toLongOrNull()
    return (seconds?.seconds ?: DEFAULT_RATE_LIMIT_DELAY).coerceIn(MIN_RATE_LIMIT_DELAY, MAX_RATE_LIMIT_DELAY)
}

/**
 * Calls Slack Web API methods with the signed-in user's credentials.
 */
internal class SlackClient(
    private val credentialsProvider: SlackCredentialsProvider,
    apiHost: String,
) {
    private val baseUrl = "https://$apiHost/api/"
    private val rateLimitGate = RateLimitGate()
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(REQUEST_TIMEOUT)
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    suspend fun call(method: String, params: Map<String, Any?> = emptyMap()): String = withContext(Dispatchers.IO) {
        try {
            callOnce(method, params, credentialsProvider.get())
        } catch (_: SlackAuthenticationException) {
            credentialsProvider.invalidate()
            callOnce(method, params, credentialsProvider.get())
        }
    }

    /**
     * Calls Slack only with credentials already in memory, so background work never opens a sign-in window.
     * Throws [SlackCredentialsUnavailable] when no session is cached.
     */
    suspend fun callCached(method: String, params: Map<String, Any?> = emptyMap()): String = withContext(Dispatchers.IO) {
        val credentials = credentialsProvider.cached()
            ?: throw SlackCredentialsUnavailable("Slack $method skipped: no cached session")
        try {
            callOnce(method, params, credentials)
        } catch (failure: SlackAuthenticationException) {
            credentialsProvider.invalidate()
            throw failure
        }
    }

    private suspend fun callOnce(method: String, params: Map<String, Any?>, credentials: SlackCredentials): String {
        val blockedFor = rateLimitGate.remaining(method)
        if (blockedFor > Duration.ZERO) throw SlackException(rateLimitMessage(method, blockedFor))
        val body = params
            .filterValues { it != null }
            .entries
            .joinToString("&") { (k, v) -> formEncode(k) + "=" + formEncode(v.toString()) }

        val request = HttpRequest.newBuilder(URI.create(baseUrl + method))
            .timeout(REQUEST_TIMEOUT)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .header(HEADER_AUTHORIZATION, AUTHORIZATION_SCHEME + credentials.xoxc)
            .header(HEADER_COOKIE, credentials.cookie)
            .header(HEADER_USER_AGENT, USER_AGENT)
            .apply {
                BROWSER_HEADERS.forEach { (name, value) -> header(name, value) }
            }
            .build()

        var attempt = 0
        while (true) {
            val response = try {
                http.awaitResponse(request)
            } catch (_: HttpTimeoutException) {
                throw SlackException("Slack $method: request timed out after ${REQUEST_TIMEOUT.toSeconds()} seconds")
            }
            val status = response.statusCode()
            val text = response.body()
            val json = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            if (json == null) {
                if (status == HTTP_FORBIDDEN) {
                    throw SlackAuthenticationException("Slack $method: HTTP $HTTP_FORBIDDEN")
                }
                throw SlackException("Slack $method: non-JSON (HTTP $status): ${text.take(200)}")
            }
            val error = json.stringOrNull(JSON_KEY_ERROR)
            if (error == SLACK_ERROR_RATE_LIMITED || status == HTTP_TOO_MANY_REQUESTS) {
                val retryAfter = response.headers().firstValue(HEADER_RETRY_AFTER).orElse(null)
                val wait = rateLimitDelayDuration(retryAfter, json)
                rateLimitGate.block(method, wait)
                if (attempt >= MAX_RATE_LIMIT_RETRIES) {
                    throw SlackException(
                        "Slack $method: rate limited after $MAX_RATE_LIMIT_RETRIES retries, " +
                            "next attempt allowed in ${rateLimitWaitSeconds(wait)}s",
                    )
                }
                if (wait > MAX_RATE_LIMIT_WAIT) {
                    throw SlackException(rateLimitMessage(method, wait))
                }
                attempt++
                delay(wait)
                continue
            }
            if (!isSlackSuccess(json)) {
                if (error == SLACK_ERROR_INVALID_AUTH || error == SLACK_ERROR_NOT_AUTHED || status == HTTP_FORBIDDEN) {
                    throw SlackAuthenticationException("Slack $method: $error (HTTP $status)")
                }
                throw SlackException("Slack $method failed: ${compact(json).take(400)}")
            }
            rateLimitGate.clear(method)
            return compact(json)
        }
    }

    /**
     * Sends the request without blocking a thread and cancels the underlying HTTP exchange when the coroutine is cancelled.
     */
    private suspend fun HttpClient.awaitResponse(request: HttpRequest): HttpResponse<String> =
        suspendCancellableCoroutine { continuation ->
            val future = sendAsync(request, HttpResponse.BodyHandlers.ofString())
            future.whenComplete { response, failure ->
                if (!continuation.isActive) return@whenComplete
                if (failure != null) {
                    continuation.resumeWithException(unwrapCompletion(failure))
                } else {
                    continuation.resume(response)
                }
            }
            continuation.invokeOnCancellation { future.cancel(true) }
        }

    private fun unwrapCompletion(failure: Throwable): Throwable =
        (failure as? CompletionException)?.cause ?: failure

    companion object {
        private val REQUEST_TIMEOUT: JavaDuration = JavaDuration.ofSeconds(30)

        fun compact(obj: JsonObject): String = Json.encodeToString(JsonObject.serializer(), obj)

        fun formEncode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)
    }
}
