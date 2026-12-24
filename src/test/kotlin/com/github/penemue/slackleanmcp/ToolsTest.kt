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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class ToolsTest {
    private val history = TOOL_DEFS.single { it.name == "conversations_history" }
    private val replies = TOOL_DEFS.single { it.name == "conversations_replies" }
    private val search = TOOL_DEFS.single { it.name == "search_messages" }

    @Test
    fun `registry contains every public tool exactly once`() {
        val expected = setOf(
            "auth_test",
            "channel_members",
            "channels_list",
            "channels_info",
            "conversations_history",
            "conversations_replies",
            "search_messages",
            "users_list",
            "users_info",
        )

        assertEquals(expected, TOOL_DEFS.map { it.name }.toSet())
        assertEquals(TOOL_DEFS.size, TOOL_DEFS.map { it.name }.distinct().size)
    }

    @Test
    fun `exact history lookup uses an inclusive single-message request`() {
        val args = buildJsonObject {
            put("channel_id", "C012AB3CD")
            put("message_ts", "1712345678.123456")
            put("limit", 50)
            put("detail", "full")
        }

        val params = history.toParams(args)

        assertEquals("C012AB3CD", params["channel"])
        assertEquals("1712345678.123456", params["latest"])
        assertEquals("true", params["inclusive"])
        assertEquals("1", params["limit"])
        assertEquals(null, params["cursor"])
    }

    @Test
    fun `ordinary history retains its limit and cursor`() {
        val args = buildJsonObject {
            put("channel_id", "C012AB3CD")
            put("cursor", "next-page")
        }

        val params = history.toParams(args)

        assertEquals("50", params["limit"])
        assertEquals("next-page", params["cursor"])
        assertEquals(null, params["latest"])
        assertEquals(null, params["inclusive"])
    }

    @Test
    fun `users info maps the exact user ID`() {
        val tool = TOOL_DEFS.single { it.name == "users_info" }
        val args = buildJsonObject { put("user_id", "U02ABCDEF") }

        assertEquals(mapOf("user" to "U02ABCDEF"), tool.toParams(args))
    }

    @Test
    fun `channel members maps the channel ID and clamps the limit`() {
        val tool = TOOL_DEFS.single { it.name == "channel_members" }
        val args = buildJsonObject {
            put("channel_id", "C012AB3CD")
            put("limit", 5000)
            put("cursor", "  next-page  ")
        }

        assertEquals(
            mapOf("channel" to "C012AB3CD", "limit" to "50", "cursor" to "next-page"),
            tool.toParams(args),
        )
    }

    @Test
    fun `channel members omits the cursor when it is unset or blank`() {
        val tool = TOOL_DEFS.single { it.name == "channel_members" }
        val args = buildJsonObject {
            put("channel_id", "C012AB3CD")
            put("cursor", "   ")
        }

        val params = tool.toParams(args)

        assertEquals("50", params["limit"])
        assertEquals(null, params["cursor"])
    }

    @Test
    fun `channel members schema requires the channel and declares paging and detail`() {
        val schema = TOOL_DEFS.single { it.name == "channel_members" }.schema

        assertEquals(listOf("channel_id"), schema.required)
        val properties = schema.properties.orEmpty()
        assertEquals("integer", (properties["limit"] as? JsonObject).str("type"))
        assertEquals("50", (properties["limit"] as? JsonObject).str("maximum"))
        assertEquals("string", (properties["cursor"] as? JsonObject).str("type"))
        assertEquals("compact", (properties["detail"] as? JsonObject).str("default"))
    }

    @Test
    fun `channels info maps the ID and requests the member count`() {
        val tool = TOOL_DEFS.single { it.name == "channels_info" }
        val args = buildJsonObject { put("channel_id", "C012AB3CD") }

        assertEquals(
            mapOf("channel" to "C012AB3CD", "include_num_members" to true),
            tool.toParams(args),
        )
    }

    @Test
    fun `filtered list requests full Slack pages instead of the output limit`() {
        val tool = TOOL_DEFS.single { it.name == "channels_list" }
        val args = buildJsonObject {
            put("filter", "general")
            put("limit", 5)
        }

        assertEquals("999", tool.toParams(args)["limit"])
    }

    @Test
    fun `unfiltered list keeps the requested limit`() {
        val tool = TOOL_DEFS.single { it.name == "users_list" }
        val args = buildJsonObject { put("limit", 50) }

        assertEquals("50", tool.toParams(args)["limit"])
    }

    @Test
    fun `unfiltered list clamps an oversized limit`() {
        val tool = TOOL_DEFS.single { it.name == "channels_list" }
        val args = buildJsonObject { put("limit", 2000) }

        assertEquals("50", tool.toParams(args)["limit"])
    }

    @Test
    fun `list schema caps limit at the maximum`() {
        val schema = TOOL_DEFS.single { it.name == "channels_list" }.schema
        val limit = schema.properties?.get("limit") as? JsonObject

        assertEquals("integer", limit.str("type"))
        assertEquals("50", limit.str("maximum"))
    }

    @Test
    fun `bounded int falls back to the default and clamps to the range`() {
        assertEquals(50, (null as JsonObject?).boundedInt("limit", 50, 50))
        assertEquals(50, buildJsonObject { put("limit", 2000) }.boundedInt("limit", 50, 50))
        assertEquals(1, buildJsonObject { put("limit", 0) }.boundedInt("limit", 50, 50))
        assertEquals(20, buildJsonObject { put("limit", "soon") }.boundedInt("limit", 20, 50))
    }

    @Test
    fun `cache covers public, private, direct and group message channel types`() {
        assertEquals(true, channelTypesCoveredByCache(null))
        assertEquals(true, channelTypesCoveredByCache("public_channel,private_channel"))
        assertEquals(true, channelTypesCoveredByCache(" private_channel , public_channel "))
        assertEquals(true, channelTypesCoveredByCache("public_channel"))
        assertEquals(true, channelTypesCoveredByCache("im,mpim"))
        assertEquals(true, channelTypesCoveredByCache("public_channel,private_channel,mpim,im"))
        assertEquals(false, channelTypesCoveredByCache("mpim,archive"))
    }

    @Test
    fun `channel types map to the cache groups that serve them in output order`() {
        assertEquals(setOf(ChannelCacheGroup.CHANNELS), channelCacheGroups(null))
        assertEquals(setOf(ChannelCacheGroup.CHANNELS), channelCacheGroups("public_channel"))
        assertEquals(setOf(ChannelCacheGroup.DIRECT_MESSAGES), channelCacheGroups("im"))
        assertEquals(
            listOf(ChannelCacheGroup.CHANNELS, ChannelCacheGroup.DIRECT_MESSAGES),
            channelCacheGroups("im,mpim,public_channel,private_channel")?.toList(),
        )
        assertEquals(null, channelCacheGroups("group"))
    }

    @Test
    fun `tool limits read caps from the environment`() {
        val env = mapOf(LIST_LIMIT_ENV to "10", MESSAGE_LIMIT_ENV to "25", SEARCH_LIMIT_ENV to "5")
        val limits = toolLimits(env::get)

        assertEquals(10, limits.listLimit)
        assertEquals(25, limits.messageLimit)
        assertEquals(5, limits.searchCount)
    }

    @Test
    fun `tool limits fall back to defaults and reject non-positive values`() {
        val defaults = toolLimits { null }

        assertEquals(DEFAULT_LIST_LIMIT, defaults.listLimit)
        assertEquals(DEFAULT_MESSAGE_LIMIT, defaults.messageLimit)
        assertEquals(DEFAULT_SEARCH_COUNT, defaults.searchCount)
        assertEquals(DEFAULT_LIST_LIMIT, toolLimits(mapOf(LIST_LIMIT_ENV to "  ")::get).listLimit)

        val error = assertFailsWith<IllegalArgumentException> { toolLimits(mapOf(LIST_LIMIT_ENV to "0")::get) }

        assertEquals("$LIST_LIMIT_ENV must be a positive number", error.message)
    }

    @Test
    fun `configured limits shape the schema and clamp arguments`() {
        val tool = toolDefs(ToolLimits(listLimit = 10)).single { it.name == "channels_list" }
        val limit = tool.schema.properties?.get("limit") as? JsonObject

        assertEquals("10", limit.str("maximum"))
        assertEquals("10", tool.toParams(buildJsonObject { put("limit", 500) })["limit"])
        assertTrue(tool.description.contains("capped at 10"))
    }

    @Test
    fun `live scan note explains the cached channel types`() {
        assertEquals(null, liveScanNote(null))
        assertEquals(null, liveScanNote("public_channel,private_channel"))
        assertEquals(null, liveScanNote("public_channel,private_channel,mpim,im"))
        assertEquals(CHANNEL_TYPES_LIVE_SCAN_NOTE, liveScanNote("public_channel,group"))
    }

    @Test
    fun `filters argument is trimmed and deduplicated`() {
        val args = buildJsonObject {
            put("filters", buildJsonArray {
                add(JsonPrimitive(" climb "))
                add(JsonPrimitive("CLIMB"))
                add(JsonPrimitive("   "))
                add(JsonPrimitive("boulder"))
            })
        }

        assertEquals(listOf("climb", "boulder"), args.filters())
        assertEquals(emptyList(), buildJsonObject { put("filters", "climb") }.filters())
    }

    @Test
    fun `filter keywords merge the single filter with the batch`() {
        assertEquals(listOf("climb", "Boulder"), filterKeywords("climb", listOf("Boulder", "climb")))
        assertEquals(listOf("climb"), filterKeywords("  climb ", emptyList()))
        assertEquals(emptyList(), filterKeywords("  ", emptyList()))
    }

    @Test
    fun `exact history lookup rejects cursor before the request`() {
        val args = buildJsonObject {
            put("channel_id", "C012AB3CD")
            put("message_ts", "1712345678.123456")
            put("cursor", "next-page")
        }

        val error = assertFailsWith<IllegalArgumentException> { history.toParams(args) }

        assertEquals("message_ts cannot be combined with cursor", error.message)
    }

    @Test
    fun `time range history forwards inclusive bounds`() {
        val args = buildJsonObject {
            put("channel_id", "C012AB3CD")
            put("oldest", "1712345678.123456")
            put("latest", "1712349999.000000")
            put("limit", 20)
        }

        val params = history.toParams(args)

        assertEquals("1712345678.123456", params["oldest"])
        assertEquals("1712349999.000000", params["latest"])
        assertEquals("true", params["inclusive"])
        assertEquals("20", params["limit"])
    }

    @Test
    fun `time range history trims the bounds and keeps the cursor`() {
        val args = buildJsonObject {
            put("channel_id", "C012AB3CD")
            put("oldest", " 1712345678 ")
            put("cursor", "next-page")
        }

        val params = history.toParams(args)

        assertEquals("1712345678", params["oldest"])
        assertEquals(null, params["latest"])
        assertEquals("true", params["inclusive"])
        assertEquals("next-page", params["cursor"])
    }

    @Test
    fun `exact history lookup rejects a time range before the request`() {
        val args = buildJsonObject {
            put("channel_id", "C012AB3CD")
            put("message_ts", "1712345678.123456")
            put("oldest", "1712345678.000000")
        }

        val error = assertFailsWith<IllegalArgumentException> { history.toParams(args) }

        assertEquals("message_ts cannot be combined with oldest or latest", error.message)
    }

    @Test
    fun `history rejects a timestamp Slack could not parse`() {
        val args = buildJsonObject {
            put("channel_id", "C012AB3CD")
            put("oldest", "yesterday")
        }

        val error = assertFailsWith<IllegalArgumentException> { history.toParams(args) }

        assertEquals("oldest must be a Unix timestamp like 1712345678.123456", error.message)
    }

    @Test
    fun `search forwards the requested sort order`() {
        val args = buildJsonObject {
            put("query", "deploy")
            put("sort", " TS ")
            put("sort_dir", "Asc")
        }

        val params = search.toParams(args)

        assertEquals("ts", params["sort"])
        assertEquals("asc", params["sort_dir"])
    }

    @Test
    fun `search accepts time sorting without a direction`() {
        val args = buildJsonObject {
            put("query", "deploy")
            put("sort", "ts")
        }

        val params = search.toParams(args)

        assertEquals("ts", params["sort"])
        assertEquals(null, params["sort_dir"])
    }

    @Test
    fun `search omits the sort arguments when they are unset or blank`() {
        val args = buildJsonObject {
            put("query", "deploy")
            put("sort", "  ")
            put("sort_dir", "")
        }

        val params = search.toParams(args)

        assertEquals(null, params["sort"])
        assertEquals(null, params["sort_dir"])
    }

    @Test
    fun `search rejects an unknown sort value`() {
        val args = buildJsonObject {
            put("query", "deploy")
            put("sort", "date")
        }

        val error = assertFailsWith<IllegalArgumentException> { search.toParams(args) }

        assertEquals("sort must be 'score' or 'ts'", error.message)
    }

    @Test
    fun `search rejects an unknown sort direction`() {
        val args = buildJsonObject {
            put("query", "deploy")
            put("sort", "ts")
            put("sort_dir", "up")
        }

        val error = assertFailsWith<IllegalArgumentException> { search.toParams(args) }

        assertEquals("sort_dir must be 'asc' or 'desc'", error.message)
    }

    @Test
    fun `search rejects a sort direction without time sorting`() {
        val args = buildJsonObject {
            put("query", "deploy")
            put("sort_dir", "desc")
        }

        val error = assertFailsWith<IllegalArgumentException> { search.toParams(args) }

        assertEquals("sort_dir requires sort=ts", error.message)
    }

    @Test
    fun `search schema lists the allowed sort values`() {
        val sort = search.schema.properties?.get("sort") as? JsonObject
        val sortDir = search.schema.properties?.get("sort_dir") as? JsonObject

        assertEquals(
            JsonArray(listOf(JsonPrimitive("score"), JsonPrimitive("ts"))),
            sort?.get("enum"),
        )
        assertEquals(
            JsonArray(listOf(JsonPrimitive("asc"), JsonPrimitive("desc"))),
            sortDir?.get("enum"),
        )
    }

    @Test
    fun `time range replies forwards inclusive bounds`() {
        val args = buildJsonObject {
            put("channel_id", "C012AB3CD")
            put("ts", "1712345678.123456")
            put("oldest", "1712345600.000000")
            put("latest", "1712349999.000000")
            put("limit", 20)
        }

        val params = replies.toParams(args)

        assertEquals("1712345600.000000", params["oldest"])
        assertEquals("1712349999.000000", params["latest"])
        assertEquals("true", params["inclusive"])
        assertEquals("1712345678.123456", params["ts"])
        assertEquals("20", params["limit"])
    }

    @Test
    fun `time range replies keeps the root ts and the cursor`() {
        val args = buildJsonObject {
            put("channel_id", "C012AB3CD")
            put("ts", "1712345678.123456")
            put("oldest", " 1712345600 ")
            put("cursor", "next-page")
        }

        val params = replies.toParams(args)

        assertEquals("1712345600", params["oldest"])
        assertEquals(null, params["latest"])
        assertEquals("true", params["inclusive"])
        assertEquals("next-page", params["cursor"])
    }

    @Test
    fun `replies omit the time range arguments when they are unset or blank`() {
        val args = buildJsonObject {
            put("channel_id", "C012AB3CD")
            put("ts", "1712345678.123456")
            put("oldest", "  ")
            put("latest", "")
        }

        val params = replies.toParams(args)

        assertEquals(null, params["oldest"])
        assertEquals(null, params["latest"])
        assertEquals(null, params["inclusive"])
    }

    @Test
    fun `replies reject a timestamp Slack could not parse`() {
        val args = buildJsonObject {
            put("channel_id", "C012AB3CD")
            put("ts", "1712345678.123456")
            put("latest", "yesterday")
        }

        val error = assertFailsWith<IllegalArgumentException> { replies.toParams(args) }

        assertEquals("latest must be a Unix timestamp like 1712345678.123456", error.message)
    }

    @Test
    fun `channels list schema declares the boolean member filter`() {
        val schema = TOOL_DEFS.single { it.name == "channels_list" }.schema
        val memberOnly = schema.properties?.get("member_only") as? JsonObject

        assertEquals("boolean", memberOnly.str("type"))
        assertEquals(null, memberOnly.str("default"))
    }

    @Test
    fun `directory list schemas declare an optional cursor`() {
        val cursors = listOf("channels_list", "users_list").map { name ->
            TOOL_DEFS.single { it.name == name }.schema.properties?.get("cursor") as? JsonObject
        }

        assertTrue(cursors.all { cursor -> cursor.str("type") == "string" && cursor.str("default") == null })
    }

    @Test
    fun `channels list does not send the cursor to Slack`() {
        val tool = TOOL_DEFS.single { it.name == "channels_list" }

        val params = tool.toParams(buildJsonObject { put("cursor", "v1:50:1a2b3c4d") })

        assertTrue("cursor" !in params)
    }

    @Test
    fun `boolean arg reads JSON booleans and the true and false strings`() {
        assertEquals(true, booleanArg(buildJsonObject { put("member_only", true) }, "member_only"))
        assertEquals(false, booleanArg(buildJsonObject { put("member_only", false) }, "member_only"))
        assertEquals(true, booleanArg(buildJsonObject { put("member_only", " True ") }, "member_only"))
        assertEquals(false, booleanArg(buildJsonObject { put("member_only", "false") }, "member_only"))
    }

    @Test
    fun `boolean arg treats absent and blank values as unset`() {
        assertEquals(null, booleanArg(null, "member_only"))
        assertEquals(null, booleanArg(buildJsonObject { put("member_only", "  ") }, "member_only"))
        assertEquals(null, booleanArg(buildJsonObject { put("member_only", JsonNull) }, "member_only"))
    }

    @Test
    fun `boolean arg rejects values that are neither true nor false`() {
        val error = assertFailsWith<IllegalArgumentException> {
            booleanArg(buildJsonObject { put("member_only", "yes") }, "member_only")
        }

        assertEquals("member_only must be true or false", error.message)
    }
}
