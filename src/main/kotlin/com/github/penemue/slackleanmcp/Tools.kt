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

import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal class ToolDef(
    val name: String,
    val description: String,
    val method: String,
    val schema: ToolSchema,
    val toParams: (JsonObject?) -> Map<String, Any?>,
)

private val AUTH_TEST_DESCRIPTION = """
    Verify Slack authentication (auth.test) with the stored user session.
    Returns the raw Slack response with the current user, team, and workspace IDs.
    Use it to check that the server is ready before calling other tools.
""".trimIndent()

private fun channelsListDescription(listLimit: Int): String = """
    List workspace channels (conversations.list), one compact line per channel.
    Each line includes the channel ID, name, topic when present, member count, and private/shared/member markers.
    A direct message line prints its peer as @username (Real Name) instead of a #name, resolved from the cached user
    list and falling back to the peer user ID; a group message prints its own mpdm- name without a hash.
    To find a channel by ID, pass its ID as filter; filter also matches names and topics case-insensitively.
    To search several keywords at once, pass them in filters (an array of strings): one call returns the union
    of matches, so batch synonyms there instead of calling the tool once per keyword.
    Pass member_only=true to keep only the conversations you belong to, channels, direct and group messages alike;
    it narrows both the cached list and a live scan, and combines with filter, filters and limit.
    Use channels_info to load the channel's full metadata by exact ID.
    limit caps the number of returned lines, not the Slack page size, and is capped at $listLimit; larger values are clamped.
    Never list all channels: pass filter, one call per keyword. If asked for "the maximum limit" or "the whole list", use limit=$listLimit with filter instead.
    Without filter, returns one page of up to limit channels and reports when more are available.
    To read the next page of a cached list, pass the cursor printed at the end of the previous page; it combines with
    filter, filters, member_only and limit, and is rejected when the cache or the filter changed the matched list or when
    the request has to scan Slack live.
    With filter, scans up to 50 pages until limit matches are found, channels are exhausted, or the 20-second scan budget runs out.
    Once the background channel and direct message lists are cached, filter runs locally against them without Slack requests and the output ends with the age of the oldest cache used; until then the tool scans Slack live.
    conversations.list is rate limited (about 20 requests per minute): when a call fails with
    "rate limited, next attempt allowed in Ns", repeating it sooner is guaranteed to fail, and repeating a filter
    that already returned "No channels matched the filter." returns the same answer.
    channel_types defaults to public_channel,private_channel and archived channels are excluded.
    public_channel and private_channel come from the cached channel list, im and mpim from the cached direct message
    list; a request spanning both returns the channels first and the direct and group messages after them.
    Any other channel_types value bypasses the caches and scans Slack live, and the output ends with a note; ask for
    DMs only when they are needed.
""".trimIndent()

private fun channelMembersDescription(listLimit: Int): String = """
    List the members of one channel (conversations.members), one compact line per member.
    Pass the channel ID from channels_list as channel_id; channels_info returns only the member count.
    Each line is the user ID followed by @username (Real Name) from the cached user directory, and the plain ID
    when the cache does not know the user yet.
    limit caps the returned lines, not the Slack page size, and is capped at $listLimit; larger values are clamped.
    A large channel is read page by page: the output ends with
    "More members available; pass cursor=<value>", and the next call continues from there.
    Use detail=full for the unmodified Slack JSON.
    conversations.members is rate limited: when a call fails with "rate limited, next attempt allowed in Ns",
    repeating it sooner is guaranteed to fail.
""".trimIndent()

private val CHANNELS_INFO_DESCRIPTION = """
    Load one channel's full metadata (conversations.info) by exact channel ID.
    Use channels_list with filter to find channel IDs by name, topic, or ID.
    Returns the unmodified Slack JSON, including topic, purpose, properties, sharing flags, and member count.
""".trimIndent()

private val CONVERSATIONS_HISTORY_DESCRIPTION = """
    Read channel or DM history (conversations.history), one compact line per message by default.
    To load one exact message, pass its channel ID as channel_id and its Slack timestamp as message_ts.
    An exact lookup fails rather than returning a nearby older message; message_ts cannot be combined with cursor.
    To read a time range, pass oldest and/or latest as Unix timestamps such as 1712345678.123456; both bounds are
    inclusive, so oldest alone reads messages at or after that ts and latest alone reads those at or before it.
    A time range combines with limit and cursor and cannot be combined with message_ts.
    Without message_ts or a time range, limit caps the page and cursor continues from the next_cursor printed by the previous call.
    Messages preserve ts, author, UTC time, text, thread/reaction/file markers; long text is truncated.
    An Authors line after the messages maps every author ID on the page to its name from the cached user directory;
    author IDs the cache does not know stay in the lines only and are omitted from the legend.
    Use detail=full for the unmodified Slack JSON, including unsupported blocks and attachments.
""".trimIndent()

private val CONVERSATIONS_REPLIES_DESCRIPTION = """
    Read a thread (conversations.replies) using the channel ID and root message timestamp ts.
    To load a message that is itself a thread root, pass its channel ID and ts.
    The root is marked ROOT and replies are indented; each compact line preserves its own ts, author, UTC time, and text.
    An Authors line after the replies maps the author IDs on the page to names from the cached user directory.
    To read part of a long thread, pass oldest and/or latest as Unix timestamps such as 1712345678.123456;
    both bounds are inclusive, and the range works together with limit and cursor.
    limit caps the page; cursor continues from the next_cursor printed by the previous call.
    Use detail=full for the unmodified Slack JSON and unsupported structured content.
""".trimIndent()

private val SEARCH_MESSAGES_DESCRIPTION = """
    Search workspace messages (search.messages) with a Slack search query.
    Each compact match includes channel ID and name, message ts, author, UTC time, and text.
    Permalink is not printed. Build it from the match: https://<workspace-host>/archives/<channel ID>/p<ts with the dot removed>,
    e.g. ts 1712345678.123456 in channel C012AB3CD becomes https://<workspace-host>/archives/C012AB3CD/p1712345678123456.
    <workspace-host> is the host part of the url field returned by auth_test (for example mycompany.slack.com).
    For a channel message, pass the returned channel ID and ts to conversations_history as message_ts.
    For a thread, pass its channel ID and root ts to conversations_replies.
    count controls page size; page selects a result page, and the output reports total and paging position.
    Results are ordered by relevance by default; pass sort=ts to order them by time, with sort_dir=desc for newest first
    (the default direction) and sort_dir=asc for oldest first. sort_dir is rejected unless sort=ts is passed.
    An Authors line after the matches, before the next-page hint, maps the author IDs on the page to names from the cached user directory.
    Use detail=full for the unmodified Slack JSON.
""".trimIndent()

private fun usersListDescription(listLimit: Int): String = """
    List workspace users (users.list), one compact line per user.
    Each line includes user ID, real name, username, optional title, and bot/deleted markers.
    To find a user by ID, pass its ID as filter; filter also matches real names, usernames, and titles case-insensitively.
    To search several keywords at once, pass them in filters (an array of strings): one call returns the union
    of matches, so batch synonyms there instead of calling the tool once per name.
    Use users_info to load the user's full profile by exact ID.
    limit caps the number of returned lines, not the Slack page size, and is capped at $listLimit; larger values are clamped.
    Never list all users: pass filter, one call per name. If asked for "the maximum limit" or "the whole list", use limit=$listLimit with filter instead.
    Without filter, returns one page of up to limit users and reports when more are available.
    To read the next page of a cached list, pass the cursor printed at the end of the previous page; it combines with
    filter, filters and limit, and is rejected when the cache or the filter changed the matched list or when the request
    has to scan Slack live.
    With filter, scans up to 50 pages until limit matches are found, users are exhausted, or the 20-second scan budget runs out.
    Once the background user list is cached, filter runs locally against it without Slack requests and the output ends with the cache age; until then the tool scans Slack live.
    users.list is rate limited (about 20 requests per minute): when a call fails with
    "rate limited, next attempt allowed in Ns", repeating it sooner is guaranteed to fail.
""".trimIndent()

private val USERS_INFO_DESCRIPTION = """
    Load one workspace user's full profile (users.info) by exact user ID.
    Use users_list with filter to find user IDs by real name, username, title, or ID.
    Returns the unmodified Slack JSON, including custom profile fields, avatars, timezone, and account flags.
""".trimIndent()

/**
 * Read-only Slack tools available to MCP clients.
 */
internal fun toolDefs(limits: ToolLimits): List<ToolDef> = listOf(
    ToolDef(
        name = "auth_test",
        description = AUTH_TEST_DESCRIPTION,
        method = "auth.test",
        schema = schema(),
    ) {
        emptyMap()
    },
    ToolDef(
        name = "channels_list",
        description = channelsListDescription(limits.listLimit),
        method = "conversations.list",
        schema = schema(
            "channel_types" to stringProperty(DEFAULT_CHANNEL_TYPES),
            "limit" to integerProperty(DEFAULT_LIST_LIMIT, limits.listLimit),
            "filter" to stringProperty(),
            "filters" to filtersProperty(),
            "member_only" to booleanProperty(),
            "cursor" to stringProperty(),
        ),
    ) { args ->
        mapOf(
            "types" to (args.str("channel_types") ?: DEFAULT_CHANNEL_TYPES),
            "limit" to slackPageLimit(args, limits.listLimit),
            "exclude_archived" to true,
        )
    },
    ToolDef(
        name = "channels_info",
        description = CHANNELS_INFO_DESCRIPTION,
        method = "conversations.info",
        schema = schema("channel_id" to stringProperty(), required = listOf("channel_id")),
    ) { args ->
        mapOf(
            "channel" to args.str("channel_id"),
            "include_num_members" to true,
        )
    },
    ToolDef(
        name = "channel_members",
        description = channelMembersDescription(limits.listLimit),
        method = "conversations.members",
        schema = schema(
            "channel_id" to stringProperty(),
            "limit" to integerProperty(DEFAULT_LIST_LIMIT, limits.listLimit),
            "cursor" to stringProperty(),
            "detail" to detailProperty(),
            required = listOf("channel_id"),
        ),
    ) { args ->
        mapOf(
            "channel" to args.str("channel_id"),
            "limit" to args.boundedInt("limit", DEFAULT_LIST_LIMIT, limits.listLimit).toString(),
            "cursor" to args.str("cursor")?.trim()?.takeIf { it.isNotEmpty() },
        )
    },
    ToolDef(
        name = "conversations_history",
        description = CONVERSATIONS_HISTORY_DESCRIPTION,
        method = "conversations.history",
        schema = schema(
            "channel_id" to stringProperty(),
            "limit" to integerProperty(DEFAULT_MESSAGE_LIMIT, limits.messageLimit),
            "cursor" to stringProperty(),
            "message_ts" to stringProperty(),
            "oldest" to stringProperty(),
            "latest" to stringProperty(),
            "detail" to detailProperty(),
            required = listOf("channel_id"),
        ),
    ) { args ->
        val messageTs = timestampArg(args, "message_ts")
        val oldest = timestampArg(args, "oldest")
        val latest = timestampArg(args, "latest")
        val cursor = args.str("cursor")?.trim()?.takeIf { it.isNotEmpty() }
        require(messageTs == null || cursor == null) { "message_ts cannot be combined with cursor" }
        require(messageTs == null || (oldest == null && latest == null)) {
            "message_ts cannot be combined with oldest or latest"
        }
        mapOf(
            "channel" to args.str("channel_id"),
            "limit" to (if (messageTs != null) "1" else args.boundedInt("limit", DEFAULT_MESSAGE_LIMIT, limits.messageLimit).toString()),
            "cursor" to cursor,
            "oldest" to oldest,
            "latest" to (messageTs ?: latest),
            "inclusive" to if (messageTs != null || oldest != null || latest != null) "true" else null,
        )
    },
    ToolDef(
        name = "conversations_replies",
        description = CONVERSATIONS_REPLIES_DESCRIPTION,
        method = "conversations.replies",
        schema = schema(
            "channel_id" to stringProperty(),
            "ts" to stringProperty(),
            "limit" to integerProperty(DEFAULT_MESSAGE_LIMIT, limits.messageLimit),
            "cursor" to stringProperty(),
            "oldest" to stringProperty(),
            "latest" to stringProperty(),
            "detail" to detailProperty(),
            required = listOf("channel_id", "ts"),
        ),
    ) { args ->
        val oldest = timestampArg(args, "oldest")
        val latest = timestampArg(args, "latest")
        mapOf(
            "channel" to args.str("channel_id"),
            "ts" to args.str("ts"),
            "limit" to args.boundedInt("limit", DEFAULT_MESSAGE_LIMIT, limits.messageLimit).toString(),
            "cursor" to args.str("cursor"),
            "oldest" to oldest,
            "latest" to latest,
            "inclusive" to if (oldest != null || latest != null) "true" else null,
        )
    },
    ToolDef(
        name = "search_messages",
        description = SEARCH_MESSAGES_DESCRIPTION,
        method = "search.messages",
        schema = schema(
            "query" to stringProperty(),
            "count" to integerProperty(DEFAULT_SEARCH_COUNT, limits.searchCount),
            "page" to integerProperty(1, 1000),
            "sort" to enumProperty("score", "ts"),
            "sort_dir" to enumProperty("asc", "desc"),
            "detail" to detailProperty(),
            required = listOf("query"),
        ),
    ) { args ->
        val sort = enumArg(args.str("sort"), SEARCH_SORTS, "sort must be 'score' or 'ts'")
        val sortDir = enumArg(args.str("sort_dir"), SEARCH_SORT_DIRECTIONS, "sort_dir must be 'asc' or 'desc'")
        require(sortDir == null || sort == "ts") { "sort_dir requires sort=ts" }
        mapOf(
            "query" to args.str("query"),
            "count" to args.boundedInt("count", DEFAULT_SEARCH_COUNT, limits.searchCount).toString(),
            "page" to (args.str("page") ?: "1"),
            "sort" to sort,
            "sort_dir" to sortDir,
        )
    },
    ToolDef(
        name = "users_list",
        description = usersListDescription(limits.listLimit),
        method = "users.list",
        schema = schema(
            "limit" to integerProperty(DEFAULT_LIST_LIMIT, limits.listLimit),
            "filter" to stringProperty(),
            "filters" to filtersProperty(),
            "cursor" to stringProperty(),
        ),
    ) { args ->
        mapOf("limit" to slackPageLimit(args, limits.listLimit))
    },
    ToolDef(
        name = "users_info",
        description = USERS_INFO_DESCRIPTION,
        method = "users.info",
        schema = schema("user_id" to stringProperty(), required = listOf("user_id")),
    ) { args ->
        mapOf("user" to args.str("user_id"))
    },
)

internal val TOOL_DEFS: List<ToolDef> = toolDefs(ToolLimits())

internal const val DEFAULT_CHANNEL_TYPES = "public_channel,private_channel"

internal const val DIRECT_MESSAGE_CHANNEL_TYPES = "im,mpim"

/**
 * Channel type groups, one per directory cache that can serve channels_list.
 */
internal enum class ChannelCacheGroup(val types: List<String>) {
    /**
     * Public and private channels served by the cached channel list.
     */
    CHANNELS(DEFAULT_CHANNEL_TYPES.split(',')),

    /**
     * Direct and group messages served by the cached direct message list.
     */
    DIRECT_MESSAGES(DIRECT_MESSAGE_CHANNEL_TYPES.split(',')),
}

/**
 * Largest page Slack returns for conversations.list and users.list; scans and directory refreshes share it.
 */
internal const val SLACK_PAGE_LIMIT = 999
internal val FILTER_SCAN_TIME_BUDGET: Duration = 20.seconds

/**
 * Default number of lines channels_list and users_list return; larger limits are clamped to the configured cap.
 */
internal const val DEFAULT_LIST_LIMIT = 50

/**
 * Default page size for conversations.history and conversations.replies.
 */
internal const val DEFAULT_MESSAGE_LIMIT = 50

/**
 * Default page size for search.messages.
 */
internal const val DEFAULT_SEARCH_COUNT = 20

internal const val LIST_LIMIT_ENV = "SLACK_LIST_LIMIT"
internal const val MESSAGE_LIMIT_ENV = "SLACK_MESSAGE_LIMIT"
internal const val SEARCH_LIMIT_ENV = "SLACK_SEARCH_COUNT"

/**
 * Output caps applied to the tool schemas and to the params sent to Slack.
 */
internal data class ToolLimits(
    val listLimit: Int = DEFAULT_LIST_LIMIT,
    val messageLimit: Int = DEFAULT_MESSAGE_LIMIT,
    val searchCount: Int = DEFAULT_SEARCH_COUNT,
)

/**
 * Reads the limit caps from the environment, falling back to the defaults when a variable is unset.
 */
internal fun toolLimits(env: (String) -> String?): ToolLimits = ToolLimits(
    listLimit = envLimit(env, LIST_LIMIT_ENV, DEFAULT_LIST_LIMIT),
    messageLimit = envLimit(env, MESSAGE_LIMIT_ENV, DEFAULT_MESSAGE_LIMIT),
    searchCount = envLimit(env, SEARCH_LIMIT_ENV, DEFAULT_SEARCH_COUNT),
)

private fun envLimit(env: (String) -> String?, name: String, default: Int): Int {
    val raw = env(name)?.trim()?.takeIf { it.isNotEmpty() } ?: return default
    val value = raw.toIntOrNull()
    require(value != null && value > 0) { "$name must be a positive number" }
    return value
}

/**
 * Read an integer argument clamped into 1..maximum so oversized requests cannot bloat the output.
 */
internal fun JsonObject?.boundedInt(key: String, default: Int, maximum: Int): Int =
    (str(key)?.toIntOrNull() ?: default).coerceIn(1, maximum)

/**
 * Read an optional boolean argument that accepts a JSON boolean or the strings "true" and "false".
 * An absent or blank value is unset, and any other value is rejected with [$key must be true or false].
 */
internal fun booleanArg(args: JsonObject?, key: String): Boolean? {
    val value = args?.get(key) ?: return null
    if (value is JsonNull) return null
    val primitive = value as? JsonPrimitive ?: throw IllegalArgumentException("$key must be true or false")
    if (!primitive.isString) {
        return primitive.booleanOrNull ?: throw IllegalArgumentException("$key must be true or false")
    }
    return when (primitive.content.trim().lowercase()) {
        "" -> null
        "true" -> true
        "false" -> false
        else -> throw IllegalArgumentException("$key must be true or false")
    }
}

private val SEARCH_SORTS = setOf("score", "ts")
private val SEARCH_SORT_DIRECTIONS = setOf("asc", "desc")

/**
 * Reads an optional argument whose value must be one of [allowed], rejecting any other value with [message].
 * An absent or blank value is unset, so the parameter is not sent and Slack's default applies.
 */
private fun enumArg(value: String?, allowed: Set<String>, message: String): String? {
    val normalized = value?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    require(normalized in allowed) { message }
    return normalized
}

private val TIMESTAMP_PATTERN = Regex("""\d+(\.\d+)?""")

/**
 * Reads an optional Slack timestamp argument, rejecting values Slack would refuse.
 */
private fun timestampArg(args: JsonObject?, key: String): String? {
    val value = args.str(key)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    require(TIMESTAMP_PATTERN.matches(value)) { "$key must be a Unix timestamp like 1712345678.123456" }
    return value
}

/**
 * Splits a channel_types value into its non-empty entries, keeping the requested order.
 */
internal fun requestedChannelTypes(channelTypes: String?): List<String> =
    channelTypes?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

/**
 * Returns the cache groups that cover every requested channel type, ordered from channels to direct messages, or
 * null when a requested type is covered by no cache and the request has to be served by a live Slack scan.
 * An absent or blank channel_types value defaults to the public and private channel types.
 */
internal fun channelCacheGroups(channelTypes: String?): Set<ChannelCacheGroup>? {
    val requested = requestedChannelTypes(channelTypes).ifEmpty { ChannelCacheGroup.CHANNELS.types }
    if (requested.any { type -> ChannelCacheGroup.entries.none { type in it.types } }) return null
    return ChannelCacheGroup.entries.filter { group -> requested.any { it in group.types } }.toSet()
}

/**
 * Tells whether the cached directory lists can serve every requested channel type.
 */
internal fun channelTypesCoveredByCache(channelTypes: String?): Boolean = channelCacheGroups(channelTypes) != null

internal const val CHANNEL_TYPES_LIVE_SCAN_NOTE =
    "Note: the cached channel lists cover public_channel, private_channel, im and mpim, so any other channel_types value is fetched by a live Slack scan."

/**
 * Returns the note to append after a live channel scan when the cache cannot serve the requested channel types.
 */
internal fun liveScanNote(channelTypes: String?): String? =
    if (channelTypesCoveredByCache(channelTypes)) null else CHANNEL_TYPES_LIVE_SCAN_NOTE

private fun slackPageLimit(args: JsonObject?, maximum: Int): String =
    if (filterKeywords(args.str("filter"), args.filters()).isEmpty()) {
        args.boundedInt("limit", DEFAULT_LIST_LIMIT, maximum).toString()
    } else {
        SLACK_PAGE_LIMIT.toString()
    }

/**
 * Reads the filters array argument, trimming blanks and dropping case-insensitive duplicates.
 */
internal fun JsonObject?.filters(): List<String> =
    ((this?.get("filters") as? JsonArray)?.filterIsInstance<JsonPrimitive>()?.map { it.content }.orEmpty())
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinctBy { it.lowercase() }

/**
 * Merges the single filter argument with the filters array into one deduplicated keyword list.
 */
internal fun filterKeywords(filter: String?, filters: List<String>): List<String> =
    (listOfNotNull(filter?.trim()?.takeIf { it.isNotEmpty() }) + filters)
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinctBy { it.lowercase() }

internal fun JsonObject?.str(key: String): String? {
    val value = this?.get(key) ?: return null
    if (value is JsonNull) return null
    return (value as? JsonPrimitive)?.content
}

private fun schema(vararg properties: Pair<String, JsonObject>, required: List<String>? = null): ToolSchema = ToolSchema(
    properties = buildJsonObject { properties.forEach { (name, schema) -> put(name, schema) } },
    required = required,
)

private fun detailProperty(): JsonObject = buildJsonObject {
    put("type", "string")
    put("default", "compact")
    put("enum", buildJsonArray {
        add(JsonPrimitive("compact"))
        add(JsonPrimitive("full"))
    })
}

private fun filtersProperty(): JsonObject = buildJsonObject {
    put("type", "array")
    put("items", buildJsonObject { put("type", "string") })
}

private fun enumProperty(vararg values: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("enum", buildJsonArray { values.forEach { add(JsonPrimitive(it)) } })
}

private fun stringProperty(default: String? = null): JsonObject = buildJsonObject {
    put("type", "string")
    default?.let { put("default", it) }
}

private fun integerProperty(default: Int, maximum: Int): JsonObject = buildJsonObject {
    put("type", "integer")
    put("default", default)
    put("maximum", maximum)
}

private fun booleanProperty(): JsonObject = buildJsonObject {
    put("type", "boolean")
}
