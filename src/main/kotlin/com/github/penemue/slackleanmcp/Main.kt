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

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.PrintStream
import java.net.URI
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

internal const val SERVER_NAME = "slack-lean-mcp"

/**
 * Guidance shown to MCP clients during initialization, aimed at keeping Slack calls cheap.
 */
internal val SERVER_INSTRUCTIONS = """
    Slack tools are read-only and rate limited. To keep calls cheap:
    - Find channels or users with channels_list / users_list plus filter, one call per keyword; never try to list everything, limit is capped at 50.
    - A call that failed with "rate limited, next attempt allowed in Ns" fails again until N seconds pass; repeating an identical filter returns the same answer.
    - For topic or text questions start with search_messages, which has its own rate limit.
    - channel_types defaults to public_channel,private_channel; adding mpim or im bypasses the cached channel list and scans Slack live.
""".trimIndent()

private const val TAG = "[$SERVER_NAME] "

/**
 * Writes diagnostics to stderr, leaving stdout available for JSON-RPC.
 */
internal fun log(message: String) = System.err.println(TAG + message)

/**
 * Serves Slack MCP over stdio, using Chrome sign-in with explicit environment credentials as fallback.
 */
fun main() {
    // Keep stdout for JSON-RPC: logging libraries initialized by the MCP SDK may otherwise corrupt the protocol.
    val protocolOutput: PrintStream = System.out
    System.setOut(System.err)

    val workspaceHost = slackWorkspaceHost(System.getenv("SLACK_WORKSPACE"))
    val credentialsProvider = EnvFallbackSlackCredentialsProvider(ChromeSlackCredentialsProvider(workspaceHost))
    credentialsProvider.warmUp()
    val slack = SlackClient(credentialsProvider = credentialsProvider, apiHost = workspaceHost)
    val channelsCache = DirectoryCache(
        itemsKey = "channels",
        fetchPage = { cursor -> fetchDirectoryPage(slack, "conversations.list", channelPageParams(cursor)) },
        format = ::formatChannel,
    )
    val usersCache = DirectoryCache(
        itemsKey = "members",
        fetchPage = { cursor -> fetchDirectoryPage(slack, "users.list", mapOf("limit" to SLACK_PAGE_LIMIT, "cursor" to cursor)) },
        format = ::formatUser,
    )

    val limits = toolLimits(System.getenv()::get)

    val server = Server(
        serverInfo = Implementation(name = SERVER_NAME, version = "1.0.0"),
        options = ServerOptions(
            capabilities = ServerCapabilities(tools = ServerCapabilities.Tools()),
        ),
        instructions = SERVER_INSTRUCTIONS,
    )

    toolDefs(limits).forEach { tool ->
        server.addTool(name = tool.name, description = tool.description, inputSchema = tool.schema) { request ->
            try {
                val params = tool.toParams(request.arguments)
                val result = when (tool.name) {
                    "users_list", "channels_list" -> {
                        val limit = request.arguments.boundedInt("limit", limits.listLimit, limits.listLimit)
                        val filter = request.arguments.str("filter")
                        val filters = request.arguments.filters()
                        val isUsers = tool.name == "users_list"
                        val channelTypes = request.arguments.str("channel_types")?.trim()?.takeIf { it.isNotEmpty() }
                        val snapshot = directorySnapshot(channelTypes, channelsCache, usersCache, isUsers)
                        if (snapshot != null) {
                            renderCachedList(
                                lines = snapshot.lines,
                                limit = limit,
                                filter = filter,
                                noun = if (isUsers) "users" else "channels",
                                snapshotAge = (System.currentTimeMillis() - snapshot.builtAtMillis).milliseconds,
                                filters = filters,
                            )
                        } else {
                            val fetchPage: suspend (String?) -> JsonObject = { cursor ->
                                val page = slack.call(tool.method, params + ("cursor" to cursor))
                                Json.parseToJsonElement(page) as JsonObject
                            }
                            if (isUsers) {
                                renderUsersList(
                                    limit = limit,
                                    filter = filter,
                                    scanBudget = FILTER_SCAN_TIME_BUDGET,
                                    filters = filters,
                                    fetchPage = fetchPage,
                                )
                            } else {
                                listOfNotNull(
                                    renderChannelsList(
                                        limit = limit,
                                        filter = filter,
                                        scanBudget = FILTER_SCAN_TIME_BUDGET,
                                        filters = filters,
                                        fetchPage = fetchPage,
                                    ),
                                    liveScanNote(channelTypes),
                                ).joinToString("\n")
                            }
                        }
                    }
                    "conversations_history", "conversations_replies", "search_messages" -> {
                        val detail = messageDetail(request.arguments.str("detail"))
                        val messageTs = request.arguments.str("message_ts")?.trim()?.takeIf { it.isNotEmpty() }
                        val raw = slack.call(tool.method, params)
                        if (tool.name == "conversations_history" && messageTs != null) {
                            renderExactHistoryMessage(
                                detail = detail,
                                raw = raw,
                                channelId = request.arguments.str("channel_id").orEmpty(),
                                messageTs = messageTs,
                            )
                        } else {
                            renderMessageResponse(detail, raw) { page ->
                                when (tool.name) {
                                    "conversations_history" -> renderConversationHistory(page)
                                    "conversations_replies" ->
                                        renderConversationReplies(page, request.arguments.str("ts")?.trim())
                                    else -> renderMessageSearch(page)
                                }
                            }
                        }
                    }
                    else -> slack.call(tool.method, params)
                }
                CallToolResult(content = listOf(TextContent(result)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CallToolResult(content = listOf(TextContent("ERROR: " + (e.message ?: e.toString()))), isError = true)
            }
        }
    }

    val transport = StdioServerTransport(
        input = System.`in`.asSource().buffered(),
        output = protocolOutput.asSink().buffered(),
    )

    credentialsProvider.use {
        runBlocking {
            val session = server.createSession(transport)
            val completed = Job()
            session.onClose { completed.complete() }
            log("stdio server ready for $workspaceHost")
            val refreshInterval = directoryRefreshInterval(System.getenv(DIRECTORY_REFRESH_ENV))
            val directories = refreshDirectories(
                caches = listOf(channelsCache, usersCache),
                log = ::log,
                refreshInterval = refreshInterval,
            )
            val keepAlive = keepSlackSessionAlive(
                ping = { slack.callCached("auth.test") },
                log = ::log,
            )
            completed.join()
            directories.cancel()
            keepAlive.cancel()
        }
    }
}

private suspend fun fetchDirectoryPage(slack: SlackClient, method: String, params: Map<String, Any?>): JsonObject =
    Json.parseToJsonElement(slack.callCached(method, params)) as JsonObject

internal val KEEP_ALIVE_INTERVAL = 1.minutes

/**
 * Pings Slack on a fixed interval so the cached session stays exercised, without ever opening a sign-in window.
 * A tick without cached credentials is skipped; any other failure is logged and the loop keeps running.
 */
internal fun CoroutineScope.keepSlackSessionAlive(
    ping: suspend () -> Unit,
    log: (String) -> Unit,
    interval: Duration = KEEP_ALIVE_INTERVAL,
): Job = launch(Dispatchers.IO) {
    while (isActive) {
        delay(interval)
        try {
            ping()
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: SlackCredentialsUnavailable) {
            log("keep-alive skipped: no cached Slack session")
        } catch (failure: Exception) {
            log("keep-alive failed: ${failure.message ?: failure}")
        }
    }
}

private fun channelPageParams(cursor: String?): Map<String, Any?> = mapOf(
    "types" to DEFAULT_CHANNEL_TYPES,
    "limit" to SLACK_PAGE_LIMIT,
    "exclude_archived" to true,
    "cursor" to cursor,
)

/**
 * Returns the cached directory snapshot when it can serve the request: the cached channel list covers
 * public and private channels only.
 */
private fun directorySnapshot(
    channelTypes: String?,
    channelsCache: DirectoryCache,
    usersCache: DirectoryCache,
    isUsers: Boolean,
): DirectoryCache.Snapshot? {
    if (isUsers) return usersCache.snapshot()
    if (!channelTypesCoveredByCache(channelTypes)) return null
    return channelsCache.snapshot()
}

internal fun slackWorkspaceHost(value: String?): String {
    val workspace = value?.trim()?.takeIf { it.isNotEmpty() }
    requireNotNull(workspace) { "SLACK_WORKSPACE is required: set it to your Slack workspace host or URL" }
    val uri = URI(if ("://" in workspace) workspace else "https://$workspace")
    require(!uri.host.isNullOrBlank()) { "SLACK_WORKSPACE must be a Slack workspace host or URL" }
    return uri.host
}
