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
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.PrintStream
import java.net.URI
import kotlin.time.Duration.Companion.milliseconds

internal const val SERVER_NAME = "slack-lean-mcp"

/**
 * Guidance shown to MCP clients during initialization, aimed at keeping Slack calls cheap.
 */
internal val SERVER_INSTRUCTIONS = """
    Slack tools are read-only and rate limited. To keep calls cheap:
    - Find channels or users with channels_list / users_list plus filter, one call per keyword; never try to list everything, limit is capped at 50.
    - A call that failed with "rate limited, next attempt allowed in Ns" fails again until N seconds pass; repeating an identical filter returns the same answer.
    - For topic or text questions start with search_messages, which has its own rate limit.
    - channel_types defaults to public_channel,private_channel; public_channel, private_channel, im and mpim are served from the cached lists, and any other type scans Slack live.
    - For the member list of one channel use channel_members with the channel ID; channels_info returns only the member count.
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
        fetchPage = { cursor ->
            fetchDirectoryPage(slack, "conversations.list", channelPageParams(DEFAULT_CHANNEL_TYPES, cursor))
        },
        format = { channel -> formatChannel(channel) },
    )
    val usersCache = DirectoryCache(
        itemsKey = "members",
        fetchPage = { cursor -> fetchDirectoryPage(slack, "users.list", mapOf("limit" to SLACK_PAGE_LIMIT, "cursor" to cursor)) },
        format = ::formatUser,
        entryOf = ::userLabelEntry,
    )
    val directMessagesCache = DirectoryCache(
        itemsKey = "channels",
        fetchPage = { cursor ->
            fetchDirectoryPage(slack, "conversations.list", channelPageParams(DIRECT_MESSAGE_CHANNEL_TYPES, cursor))
        },
        format = { channel -> formatChannel(channel) { id -> usersCache.entry(id) } },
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
                        val cursor = request.arguments.str("cursor")?.trim()?.takeIf { it.isNotEmpty() }
                        val isUsers = tool.name == "users_list"
                        val noun = if (isUsers) "users" else "channels"
                        val channelTypes = request.arguments.str("channel_types")?.trim()?.takeIf { it.isNotEmpty() }
                        val memberOnly = !isUsers && booleanArg(request.arguments, "member_only") == true
                        val keepAllLines: (String) -> Boolean = { true }
                        val keepLine: (String) -> Boolean = if (memberOnly) ::isMemberChannelLine else keepAllLines
                        val emptyMessage = if (memberOnly) ::memberChannelsEmptyMessage else null
                        val snapshot = directorySnapshot(
                            channelTypes = channelTypes,
                            channelsCache = channelsCache,
                            directMessagesCache = directMessagesCache,
                            usersCache = usersCache,
                            isUsers = isUsers,
                        )
                        if (snapshot != null) {
                            renderCachedList(
                                lines = snapshot.lines,
                                limit = limit,
                                filter = filter,
                                noun = noun,
                                snapshotAge = (System.currentTimeMillis() - snapshot.builtAtMillis).milliseconds,
                                filters = filters,
                                keepLine = keepLine,
                                emptyMessage = emptyMessage,
                                cursor = cursor,
                            )
                        } else {
                            rejectLiveScanCursor(cursor, noun)
                            val fetchPage: suspend (String?) -> JsonObject = { pageCursor ->
                                val page = slack.call(tool.method, params + ("cursor" to pageCursor))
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
                                        userLabel = { id -> usersCache.entry(id) },
                                        keepLine = keepLine,
                                        emptyMessage = emptyMessage,
                                        fetchPage = fetchPage,
                                    ),
                                    liveScanNote(channelTypes),
                                ).joinToString("\n")
                            }
                        }
                    }
                    "channel_members" -> {
                        val detail = messageDetail(request.arguments.str("detail"))
                        val limit = request.arguments.boundedInt("limit", DEFAULT_LIST_LIMIT, limits.listLimit)
                        val userLabel: (String) -> String? = { id -> usersCache.entry(id) }
                        val raw = slack.call(tool.method, params)
                        renderMessageResponse(detail, raw) { page -> renderChannelMembers(page, limit, userLabel) }
                    }
                    "conversations_history", "conversations_replies", "search_messages" -> {
                        val detail = messageDetail(request.arguments.str("detail"))
                        val messageTs = request.arguments.str("message_ts")?.trim()?.takeIf { it.isNotEmpty() }
                        val userLabel: (String) -> String? = { id -> usersCache.entry(id) }
                        val raw = slack.call(tool.method, params)
                        if (tool.name == "conversations_history" && messageTs != null) {
                            renderExactHistoryMessage(
                                detail = detail,
                                raw = raw,
                                channelId = request.arguments.str("channel_id").orEmpty(),
                                messageTs = messageTs,
                                userLabel = userLabel,
                            )
                        } else {
                            renderMessageResponse(detail, raw) { page ->
                                when (tool.name) {
                                    "conversations_history" -> renderConversationHistory(page, userLabel)
                                    "conversations_replies" -> renderConversationReplies(
                                        page,
                                        request.arguments.str("ts")?.trim(),
                                        userLabel,
                                    )
                                    else -> renderMessageSearch(page, userLabel)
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
                caches = listOf(channelsCache, usersCache, directMessagesCache),
                log = ::log,
                refreshInterval = refreshInterval,
            )
            completed.join()
            directories.cancel()
        }
    }
}

private suspend fun fetchDirectoryPage(slack: SlackClient, method: String, params: Map<String, Any?>): JsonObject =
    Json.parseToJsonElement(slack.callCached(method, params)) as JsonObject


private fun channelPageParams(types: String, cursor: String?): Map<String, Any?> = mapOf(
    "types" to types,
    "limit" to SLACK_PAGE_LIMIT,
    "exclude_archived" to true,
    "cursor" to cursor,
)

/**
 * Returns the cached channel snapshots that can serve the request, in output order, or null when the request has to
 * be served by a live Slack scan: some channel type is covered by no cache, or a needed snapshot is not built yet.
 */
private fun channelSnapshots(
    channelTypes: String?,
    channelsCache: DirectoryCache,
    directMessagesCache: DirectoryCache,
): List<DirectoryCache.Snapshot>? {
    val groups = channelCacheGroups(channelTypes) ?: return null
    val snapshots = mutableListOf<DirectoryCache.Snapshot>()
    if (ChannelCacheGroup.CHANNELS in groups) snapshots += channelsCache.snapshot() ?: return null
    if (ChannelCacheGroup.DIRECT_MESSAGES in groups) snapshots += directMessagesCache.snapshot() ?: return null
    return snapshots
}

/**
 * Returns the cached directory snapshot when the caches can serve the request. A channel request spanning both the
 * channel and the direct message caches is merged, with channels first and the oldest snapshot age.
 */
private fun directorySnapshot(
    channelTypes: String?,
    channelsCache: DirectoryCache,
    directMessagesCache: DirectoryCache,
    usersCache: DirectoryCache,
    isUsers: Boolean,
): DirectoryCache.Snapshot? {
    if (isUsers) return usersCache.snapshot()
    val snapshots = channelSnapshots(channelTypes, channelsCache, directMessagesCache) ?: return null
    return mergeSnapshots(snapshots)
}

internal fun slackWorkspaceHost(value: String?): String {
    val workspace = value?.trim()?.takeIf { it.isNotEmpty() }
    requireNotNull(workspace) { "SLACK_WORKSPACE is required: set it to your Slack workspace host or URL" }
    val uri = URI(if ("://" in workspace) workspace else "https://$workspace")
    require(!uri.host.isNullOrBlank()) { "SLACK_WORKSPACE must be a Slack workspace host or URL" }
    return uri.host
}
