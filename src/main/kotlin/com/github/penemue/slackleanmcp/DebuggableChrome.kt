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

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Chrome uses a dedicated persistent profile and a localhost DevTools connection.
 */
internal class DebuggableChrome private constructor(
    private val process: Process,
    private val connection: DevToolsConnection,
) : AutoCloseable {
    val isAlive: Boolean get() = process.isAlive

    private var lastDiagnosticAt = 0L
    private var lastWorkspaceActivationAt: Long? = null

    fun slackCredentials(workspaceHost: String): SlackCredentials? {
        val cookies = connection.call("Storage.getCookies")
            ?.let(::devToolsCookies)
            .orEmpty()
            .filter { it.domain == "slack.com" || it.domain.endsWith(".slack.com") }
        val hasSessionCookie = cookies.any { it.name == "d" && it.value.isNotBlank() }
        val targets = connection.call("Target.getTargets")
        val targetId = targets?.let { slackPageTarget(it, workspaceHost) }
        val state = targetId?.let { targetId ->
            withPageSession(targetId) { sessionId ->
                val pageState = slackPageState(sessionId)
                if (hasSessionCookie && pageState != null) openWorkspaceIfNeeded(sessionId, workspaceHost, pageState)
                pageState
            }
        }
        val token = state?.config?.let { slackToken(it, workspaceHost) }
        if (hasSessionCookie && token != null) {
            return SlackCredentials(token, cookies.joinToString("; ") { "${it.name}=${it.value}" })
        }

        val now = System.nanoTime()
        if (now - lastDiagnosticAt >= DIAGNOSTIC_INTERVAL_NANOS) {
            lastDiagnosticAt = now
            val pages = targets?.let(::devToolsPageHosts).orEmpty().joinToString(",")
            val missing = buildList {
                if (!hasSessionCookie) add("d cookie")
                if (token == null) add("xoxc token")
            }
            System.err.println(
                "Slack sign-in waiting: workspace=$workspaceHost pages=${pages.ifEmpty { "none" }} " +
                    "ready=${state?.ready ?: "target-not-ready"} missing=${missing.joinToString(",")}"
            )
        }
        return null
    }

    private fun <T> withPageSession(targetId: String, block: (String) -> T): T? {
        val attached = connection.call(
            "Target.attachToTarget",
            buildJsonObject { put("targetId", targetId); put("flatten", true) },
        ) ?: return null
        val sessionId = attached.stringValue("sessionId") ?: return null
        return try {
            block(sessionId)
        } finally {
            connection.call("Target.detachFromTarget", buildJsonObject { put("sessionId", sessionId) })
        }
    }

    private fun slackPageState(sessionId: String): SlackPageState? {
        val value = connection.call(
            "Runtime.evaluate",
            buildJsonObject {
                put(
                    "expression",
                    "({ready: document.readyState, config: localStorage.getItem('localConfig_v2'), url: location.href})",
                )
                put("returnByValue", true)
            },
            sessionId,
        )?.get("result") as? JsonObject
        return (value?.get("value") as? JsonObject)?.let {
            SlackPageState(it.stringValue("ready"), it.stringValue("config"), it.stringValue("url"))
        }
    }

    private fun openWorkspaceIfNeeded(sessionId: String, workspaceHost: String, state: SlackPageState) {
        if (state.config != null || !isSlackWorkspacePicker(state)) return
        val now = System.nanoTime()
        val lastAttempt = lastWorkspaceActivationAt
        if (lastAttempt != null && now - lastAttempt < WORKSPACE_ACTIVATION_INTERVAL.toNanos()) return
        lastWorkspaceActivationAt = now

        val hostLiteral = JsonPrimitive(workspaceHost).toString()
        connection.call(
            "Runtime.evaluate",
            buildJsonObject {
                put(
                    "expression",
                    """
                    (() => {
                        const workspaceHost = $hostLiteral;
                        const link = Array.from(document.querySelectorAll('a[href]')).find((anchor) => {
                            try {
                                const url = new URL(anchor.href, location.href);
                                return url.protocol === 'https:' && url.host === workspaceHost &&
                                    url.pathname === '/ssb/redirect';
                            } catch {
                                return false;
                            }
                        });
                        if (!link) return false;
                        link.click();
                        return true;
                    })()
                    """.trimIndent(),
                )
                put("returnByValue", true)
            },
            sessionId,
        )
    }

    fun showsPage(): Boolean? = connection.call("Target.getTargets")?.let(::devToolsShowsPage)

    override fun close() {
        connection.call("Browser.close")
        connection.close()
        process.stop()
    }

    companion object {
        fun open(url: String, portTimeout: Duration, chrome: String = chromeCommand()): DebuggableChrome {
            val profileDirectory = prepareChromeProfileDirectory(chromeProfileDirectory())
            Files.deleteIfExists(profileDirectory.resolve(DEVTOOLS_ACTIVE_PORT_FILE))
            val process = startChrome(command(chrome, profileDirectory, url))
            var connection: DevToolsConnection? = null
            try {
                connection = DevToolsConnection.open(profileDirectory, portTimeout, process)
                requireOwnBrowser(process, connection, profileDirectory)
                return DebuggableChrome(process, connection)
            } catch (failure: Exception) {
                connection?.close()
                process.stop()
                throw failure
            }
        }

        private fun requireOwnBrowser(process: Process, connection: DevToolsConnection, profileDirectory: Path) {
            val browserPid = connection.call("SystemInfo.getProcessInfo")?.let(::devToolsBrowserPid)
            check(browserPid != null) { "Chrome did not report its browser process id" }
            check(browserPid == process.pid()) {
                "Chrome profile $profileDirectory is already used by browser process $browserPid; " +
                    "close it or set SLACK_CHROME_PROFILE to another directory"
            }
        }

        private fun startChrome(command: List<String>): Process =
            try {
                ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            } catch (failure: IOException) {
                throw IllegalStateException("Google Chrome could not be started: ${failure.message}", failure)
            }

        private fun command(chrome: String, profileDirectory: Path, url: String): List<String> = listOf(
            chrome,
            "--user-data-dir=$profileDirectory",
            "--use-mock-keychain",
            "--no-first-run",
            "--no-default-browser-check",
            "--remote-debugging-port=0",
            url,
        )

        private fun chromeCommand(): String {
            System.getenv("SLACK_CHROME")?.takeIf { it.isNotBlank() }?.let { return it }
            return CHROME_CANDIDATES.firstOrNull { Files.isExecutable(Path.of(it)) }
                ?: throw IllegalStateException("Google Chrome was not found. Install it or set SLACK_CHROME.")
        }

        private val CHROME_CANDIDATES = listOf(
            "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
            "${System.getProperty("user.home")}/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
        )
    }
}

private val WORKSPACE_ACTIVATION_INTERVAL: Duration = Duration.ofSeconds(5)
private const val DEVTOOLS_ACTIVE_PORT_FILE = "DevToolsActivePort"

/**
 * Restricts the profile directory to the current user on POSIX file systems.
 */
internal fun prepareChromeProfileDirectory(profileDirectory: Path): Path {
    Files.createDirectories(profileDirectory)
    try {
        Files.setPosixFilePermissions(
            profileDirectory,
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            ),
        )
    } catch (_: UnsupportedOperationException) {
        // Non-POSIX file systems do not support owner-only POSIX permissions.
    }
    return profileDirectory
}

private fun Process.stop() {
    var interrupted = false
    fun waitForExit(timeoutSeconds: Long): Boolean {
        while (true) {
            try {
                return waitFor(timeoutSeconds, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
    }
    try {
        if (!waitForExit(3)) {
            destroy()
            if (!waitForExit(2)) {
                destroyForcibly()
                waitForExit(2)
            }
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

internal data class ChromeCookie(val name: String, val value: String, val domain: String)

internal fun devToolsCookies(result: JsonObject): List<ChromeCookie> =
    (result["cookies"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { cookie ->
        val name = cookie.stringValue("name")
        val value = cookie.stringValue("value")
        val domain = cookie.stringValue("domain")
        if (name == null || value == null || domain == null) null else ChromeCookie(name, value, domain)
    }

internal fun devToolsShowsPage(result: JsonObject): Boolean =
    (result["targetInfos"] as? JsonArray).orEmpty().any { it is JsonObject && it.stringValue("type") == "page" }

internal fun devToolsPort(lines: List<String>): Pair<Int, String>? {
    if (lines.size < 2 || !lines[1].startsWith("/")) return null
    return lines[0].toIntOrNull()?.let { it to lines[1] }
}

internal fun devToolsBrowserPid(result: JsonObject): Long? =
    (result["processInfo"] as? JsonArray).orEmpty()
        .filterIsInstance<JsonObject>()
        .firstOrNull { it.stringValue("type") == "browser" }
        ?.let { (it["id"] as? JsonPrimitive)?.longOrNull }

internal fun slackToken(localConfig: String, workspaceHost: String): String? =
    runCatching {
        val teams = Json.parseToJsonElement(localConfig).jsonObject["teams"] as? JsonObject
        teams?.values.orEmpty().mapNotNull { it as? JsonObject }
            .firstOrNull { it.matchesWorkspace(workspaceHost) }
            ?.stringValue("token")
            ?.takeIf { token -> token.startsWith("xoxc-") }
    }.getOrNull()

private fun JsonObject.matchesWorkspace(workspaceHost: String): Boolean {
    val urlHost = stringValue("url")?.let { url -> runCatching { URI(url).host }.getOrNull() }
    val domain = stringValue("domain")
    return urlHost?.equals(workspaceHost, ignoreCase = true) == true ||
        domain?.equals(workspaceHost, ignoreCase = true) == true ||
        domain?.let { "$it.slack.com" }?.equals(workspaceHost, ignoreCase = true) == true
}

internal fun JsonObject.stringValue(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal class DevToolsConnection private constructor(
    private val socket: WebSocket,
    private val responses: ConcurrentHashMap<Int, CompletableFuture<JsonObject?>>,
    private val nextId: AtomicInteger,
) : AutoCloseable {
    fun call(method: String, params: JsonObject? = null, sessionId: String? = null): JsonObject? {
        val id = nextId.incrementAndGet()
        val response = CompletableFuture<JsonObject?>()
        responses[id] = response
        return try {
            val message = buildJsonObject {
                put("id", id)
                put("method", method)
                params?.let { put("params", it) }
                sessionId?.let { put("sessionId", it) }
            }
            socket.sendText(message.toString(), true).get(CALL_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
            response.get(CALL_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        } finally {
            responses.remove(id)
        }
    }

    override fun close() = socket.abort()

    companion object {
        private val CALL_TIMEOUT: Duration = Duration.ofSeconds(5)
        private val httpClient: HttpClient = HttpClient.newBuilder().connectTimeout(CALL_TIMEOUT).build()

        fun open(profileDirectory: Path, timeout: Duration, process: Process): DevToolsConnection {
            val deadline = System.nanoTime() + timeout.toNanos()
            val portFile = profileDirectory.resolve(DEVTOOLS_ACTIVE_PORT_FILE)
            while (true) {
                val port = runCatching { devToolsPort(Files.readAllLines(portFile)) }.getOrNull()
                if (port != null) connect(port)?.let { return it }
                check(process.isAlive) {
                    "Chrome exited before opening its DevTools port; profile $profileDirectory may be used by another browser"
                }
                check(System.nanoTime() < deadline) { "Chrome did not open its DevTools port within ${timeout.toSeconds()} seconds" }
                Thread.sleep(PORT_POLL_INTERVAL_MS)
            }
        }

        private fun connect(port: Pair<Int, String>): DevToolsConnection? {
            val responses = ConcurrentHashMap<Int, CompletableFuture<JsonObject?>>()
            val listener = object : WebSocket.Listener {
                private val text = StringBuilder()
                override fun onOpen(webSocket: WebSocket) { webSocket.request(1) }
                override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletableFuture<*>? {
                    text.append(data)
                    if (last) {
                        receive(responses, text.toString())
                        text.setLength(0)
                    }
                    webSocket.request(1)
                    return null
                }
            }
            return try {
                val socket = httpClient.newWebSocketBuilder()
                    .buildAsync(URI("ws://127.0.0.1:${port.first}${port.second}"), listener)
                    .get(CALL_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                DevToolsConnection(socket, responses, AtomicInteger())
            } catch (_: Exception) {
                null
            }
        }

        private fun receive(responses: ConcurrentHashMap<Int, CompletableFuture<JsonObject?>>, text: String) {
            val message = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
            val id = (message["id"] as? JsonPrimitive)?.int ?: return
            responses.remove(id)?.complete(message["result"] as? JsonObject)
        }

        private const val PORT_POLL_INTERVAL_MS = 200L
    }
}
