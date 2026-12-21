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

import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

internal data class SlackCredentials(val xoxc: String, val cookie: String)

internal interface SlackCredentialsProvider : AutoCloseable {
    fun get(): SlackCredentials

    /**
     * Returns credentials already available without starting a sign-in, or null when none are available.
     */
    fun cached(): SlackCredentials?
    fun warmUp() = Unit
    fun invalidate()
    override fun close() = Unit
}

/**
 * Uses Chrome sign-in first and explicit environment credentials only when Chrome cannot provide them.
 */
internal class EnvFallbackSlackCredentialsProvider(
    private val automatic: SlackCredentialsProvider,
    private val variables: Map<String, String> = System.getenv(),
) : SlackCredentialsProvider {
    private val lock = Any()
    private var fallback: SlackCredentials? = null
    private var rejectedFallback: SlackCredentials? = null

    override fun get(): SlackCredentials {
        try {
            return automatic.get()
        } catch (automaticFailure: Exception) {
            val credentials = fromEnvironment() ?: throw automaticFailure
            val accepted = synchronized(lock) {
                if (credentials == rejectedFallback) {
                    false
                } else {
                    fallback = credentials
                    true
                }
            }
            if (!accepted) throw automaticFailure
            return credentials
        }
    }

    override fun invalidate() {
        synchronized(lock) {
            fallback?.let { rejectedFallback = it }
            fallback = null
        }
        automatic.invalidate()
    }

    override fun cached(): SlackCredentials? {
        automatic.cached()?.let { return it }
        val credentials = fromEnvironment() ?: return null
        return synchronized(lock) {
            if (credentials == rejectedFallback) {
                null
            } else {
                fallback = credentials
                credentials
            }
        }
    }

    override fun warmUp() = automatic.warmUp()

    override fun close() = automatic.close()

    private fun fromEnvironment(): SlackCredentials? {
        val xoxc = variables["SLACK_XOXC_TOKEN"]?.takeIf { it.isNotBlank() } ?: return null
        val cookie = variables["SLACK_COOKIE"]?.takeIf { it.isNotBlank() } ?: return null
        return SlackCredentials(xoxc, cookie)
    }
}

/**
 * Starts one background sign-in and caches its result until Slack rejects the credentials.
 */
internal class ChromeSlackCredentialsProvider(
    private val workspaceHost: String,
    private val loginTimeout: Duration = Duration.ofMinutes(15),
    private val signIn: () -> SlackCredentials = { signInInWindow(workspaceHost, loginTimeout) },
) : SlackCredentialsProvider {
    private val lifecycle = Any()
    private val lock = Any()
    private var credentials: SlackCredentials? = null
    private var signInFuture: Future<Result<SlackCredentials>>? = null
    private var closed = false
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "slack-sign-in").apply { isDaemon = true }
    }

    override fun get(): SlackCredentials {
        synchronized(lock) { credentials?.let { return it } }
        val finished = synchronized(lifecycle) { signInFuture }?.takeIf { it.isDone }?.get()
        finished?.getOrNull()?.let {
            synchronized(lock) { credentials = it }
            return it
        }
        // A completed failure must not poison later requests: start a fresh sign-in attempt.
        val future = requestSignIn()
        return try {
            val result = future.get(WAIT_FOR_SIGN_IN.toMillis(), TimeUnit.MILLISECONDS)
            result.getOrThrow().also { loaded ->
                synchronized(lock) { credentials = loaded }
            }
        } catch (_: java.util.concurrent.TimeoutException) {
            throw SlackSignInRequired("Slack sign-in is still in progress in the opened Chrome window; repeat the request shortly.")
        }
    }

    override fun cached(): SlackCredentials? {
        synchronized(lock) { credentials?.let { return it } }
        val finished = synchronized(lifecycle) { signInFuture }?.takeIf { it.isDone && !it.isCancelled }?.get()
        return finished?.getOrNull()?.also { loaded ->
            synchronized(lock) { credentials = loaded }
        }
    }

    override fun warmUp() {
        synchronized(lock) { if (credentials != null) return }
        requestSignIn()
    }

    override fun invalidate() {
        synchronized(lock) { credentials = null }
        synchronized(lifecycle) { signInFuture = signInFuture?.takeUnless { it.isDone } }
    }

    private fun requestSignIn(): Future<Result<SlackCredentials>> {
        synchronized(lifecycle) {
            check(!closed) { "Slack sign-in is closed" }
            if (signInFuture?.isDone != false) {
                signInFuture = executor.submit<Result<SlackCredentials>> {
                    runCatching { signIn() }
                        .onFailure { if (it !is InterruptedException) System.err.println("Slack sign-in failed: ${it.message}") }
                        .onSuccess { System.err.println("Slack sign-in completed.") }
                }
            }
            return signInFuture!!
        }
    }

    override fun close() {
        val future = synchronized(lifecycle) {
            if (closed) return
            closed = true
            signInFuture
        }
        future?.cancel(true)
        executor.shutdownNow()
        executor.awaitTermination(STOP_TIMEOUT.toSeconds(), TimeUnit.SECONDS)
    }
}

internal class SlackSignInRequired(message: String) : IllegalStateException(message)

private fun signInInWindow(workspaceHost: String, timeout: Duration): SlackCredentials {
    System.err.println("Waiting for Slack sign-in in the opened Chrome window.")
    val deadline = System.nanoTime() + timeout.toNanos()
    ensureSignInRunning()
    val credentials = DebuggableChrome.open("https://$workspaceHost/", PORT_TIMEOUT).use { chrome ->
        awaitCredentials(chrome, workspaceHost, deadline)
    }
    if (credentials != null) return credentials
    error("Slack sign-in was not completed within ${timeout.toMinutes()} minutes or the Chrome window was closed")
}

private fun awaitCredentials(chrome: DebuggableChrome, workspaceHost: String, deadline: Long): SlackCredentials? {
    val openedAt = System.nanoTime()
    while (System.nanoTime() < deadline) {
        ensureSignInRunning()
        chrome.slackCredentials(workspaceHost)?.let { return it }
        ensureSignInRunning()
        if (!chrome.isAlive) return null
        if (chrome.showsPage() == false && System.nanoTime() - openedAt >= SETTLE_NANOS) return null
        Thread.sleep(POLL_INTERVAL_MS)
    }
    return null
}

private fun ensureSignInRunning() {
    if (Thread.currentThread().isInterrupted) throw InterruptedException("Slack sign-in was cancelled")
}

private const val POLL_INTERVAL_MS = 500L
private const val SETTLE_NANOS = 3_000_000_000L
private val PORT_TIMEOUT: Duration = Duration.ofSeconds(10)
private val STOP_TIMEOUT: Duration = Duration.ofSeconds(15)
private val WAIT_FOR_SIGN_IN: Duration = Duration.ofSeconds(20)
