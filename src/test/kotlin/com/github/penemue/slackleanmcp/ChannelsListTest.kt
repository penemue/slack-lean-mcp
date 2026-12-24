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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.ZERO

class ChannelsListTest {
    @Test
    fun `renders a full channel without extra Slack fields`() {
        val channel = buildJsonObject {
            put("id", "C012AB3CD")
            put("name", "general")
            put("name_normalized", "general")
            put("created", 1449252889)
            put("creator", "U012AB3CD")
            put("updated", 1678229664000)
            put("is_channel", true)
            put("is_archived", false)
            put("is_general", true)
            put("unlinked", 0)
            put("num_members", 128)
            put("context_team_id", "T0123456")
            put("parent_conversation", JsonNull)
            put("previous_names", buildJsonArray {})
            put("shared_team_ids", buildJsonArray { add(JsonPrimitive("T0123456")) })
            put("pending_shared", buildJsonArray {})
            put("pending_connected_team_ids", buildJsonArray {})
            put("last_read", "0000000000.000000")
            put("is_slackbot_channel_posting_restricted", false)
            put("is_slackbot_channel_ai_restricted", false)
            put("is_slackbot_channel_eligible", true)
            put("is_slackbot_channel_enabled", true)
            put("topic", buildJsonObject {
                put("value", "Company-wide announcements")
                put("creator", "U012AB3CD")
                put("last_set", 1449252889)
            })
            put("purpose", buildJsonObject {
                put("value", "Noise that must not leak")
                put("creator", "U012AB3CD")
                put("last_set", 1449252889)
            })
            put("properties", buildJsonObject {
                put("canvas", buildJsonObject { put("file_id", "F05JMN0CM7Y") })
                put("meeting_notes", buildJsonObject { put("file_id", "F05JMN0CM7Y") })
                put("tabs", buildJsonArray { add(buildJsonObject { put("type", "files") }) })
                put("tabz", buildJsonArray { add(buildJsonObject { put("type", "files") }) })
            })
        }

        assertEquals("C012AB3CD  #general — Company-wide announcements (128 members)", render(page(channel)))
    }

    @Test
    fun `omits topic and member count when missing`() {
        val result = render(page(
            channel("C1", name = "plain"),
            channel("C2", name = "empty-topic", topic = ""),
            channel("C3", name = "topical", topic = "Topic"),
            channel("C4", name = "counted", numMembers = 0),
        ))

        assertEquals(
            "C1  #plain\nC2  #empty-topic\nC3  #topical — Topic\nC4  #counted (0 members)",
            result,
        )
    }

    @Test
    fun `marks private and shared channels`() {
        val result = render(page(
            channel("C1", name = "private", isPrivate = true),
            channel("C2", name = "shared", isShared = true),
            channel("C3", name = "external", isExtShared = true),
            channel("C4", name = "both", isPrivate = true, isExtShared = true),
        ))

        assertEquals(
            "C1  #private [private]\nC2  #shared [shared]\nC3  #external [shared]\nC4  #both [private] [shared]",
            result,
        )
    }

    @Test
    fun `filter matches Cyrillic topics case insensitively`() {
        val result = render(page(
            channel("C1", name = "announcements", topic = "Общие объявления"),
            channel("C2", name = "random", topic = "Anything"),
        ), filter = "оБщИе")

        assertEquals("C1  #announcements — Общие объявления", result)
    }

    @Test
    fun `filter matches identifiers and names`() {
        val page = page(channel("C012AB3CD", name = "general", topic = "Company-wide announcements"))
        val line = "C012AB3CD  #general — Company-wide announcements"

        assertEquals(line, render(page, filter = "c012ab3cd"))
        assertEquals(line, render(page, filter = "GENERAL"))
    }

    @Test
    fun `limit caps output lines and reports channels left in the page`() {
        val result = render(page(
            channel("C1", name = "one"),
            channel("C2", name = "two"),
            channel("C3", name = "three"),
        ), limit = 2)

        assertEquals(
            "C1  #one\nC2  #two\n… more channels not shown; use filter to narrow the search",
            result,
        )
    }

    @Test
    fun `reports a next cursor without following it when there is no filter`() = runBlocking {
        var requests = 0
        val result = renderChannelsList(limit = 200, filter = null) {
            requests++
            page(channel("C1", name = "one"), nextCursor = "next")
        }

        assertEquals(1, requests)
        assertEquals(
            "C1  #one\n… more channels not shown; use filter to narrow the search",
            result,
        )
    }

    @Test
    fun `filtered search follows cursors until enough matches are found`() = runBlocking {
        val pages = mapOf<String?, JsonObject>(
            null to page(channel("C1", name = "one"), nextCursor = "page-2"),
            "page-2" to page(channel("C2", name = "two", topic = "Target Two"), nextCursor = "page-3"),
            "page-3" to page(channel("C3", name = "three", topic = "Target Three")),
        )
        val requestedCursors = mutableListOf<String?>()

        val result = renderChannelsList(limit = 2, filter = "target") { cursor ->
            requestedCursors += cursor
            pages.getValue(cursor)
        }

        assertEquals(listOf(null, "page-2", "page-3"), requestedCursors)
        assertEquals("C2  #two — Target Two\nC3  #three — Target Three", result)
    }

    @Test
    fun `filtered search reports the page limit and scanned channel count`() = runBlocking {
        var requests = 0

        val result = renderChannelsList(limit = 200, filter = "missing") {
            requests++
            page(
                channel("C$requests", name = "channel$requests"),
                nextCursor = "page-${requests + 1}",
            )
        }

        assertEquals(50, requests)
        assertEquals(
            "No channels matched the filter.\n" +
                "Search is incomplete: scanned 50 channels across 50 pages; more channels remain.",
            result,
        )
    }

    @Test
    fun `filtered search stops when the time budget runs out`() = runBlocking {
        var requests = 0

        val result = renderChannelsList(limit = 200, filter = "target", scanBudget = ZERO) {
            requests++
            page(
                channel("C$requests", name = "channel$requests"),
                nextCursor = "page-${requests + 1}",
            )
        }

        assertEquals(1, requests)
        assertEquals(
            "No channels matched the filter.\n" +
                "Search stopped after 1 page: the 0s scan budget ran out; narrow the filter to find the rest.",
            result,
        )
    }

    @Test
    fun `filtered search keeps matches when a later page fails`() = runBlocking {
        val result = renderChannelsList(limit = 200, filter = "target") { cursor ->
            if (cursor == null) {
                page(channel("C1", name = "one", topic = "Target One"), nextCursor = "page-2")
            } else {
                throw SlackException("Slack conversations.list: rate limited after 3 retries")
            }
        }

        assertEquals(
            "C1  #one — Target One\n" +
                "Search stopped early after 1 page: Slack conversations.list: rate limited after 3 retries",
            result,
        )
    }

    @Test
    fun `reports when no channels match the filter`() {
        val result = render(page(channel("C1", name = "one")), filter = "missing")

        assertEquals("No channels matched the filter.", result)
    }

    @Test
    fun `reports when there are no channels`() {
        assertEquals("No channels found.", render(page()))
    }

    @Test
    fun `direct messages print the peer from the cached user labels`() {
        val labels = { id: String -> if (id == "U02ABCDEF") "@john.doe (John Doe)" else null }
        val page = page(directMessage("D012AB3CD", peer = "U02ABCDEF"))

        assertEquals("D012AB3CD  @john.doe (John Doe)", render(page, userLabel = labels))
        assertEquals("D012AB3CD  @john.doe (John Doe)", render(page, filter = "JOHN", userLabel = labels))
    }

    @Test
    fun `direct messages fall back to the peer ID without a cached label`() {
        val page = page(directMessage("D012AB3CD", peer = "U02ABCDEF"))

        assertEquals("D012AB3CD  U02ABCDEF", render(page))
        assertEquals(
            "D012AB3CD  U02ABCDEF",
            render(page, userLabel = { id -> if (id == "U07OTHER") "@other" else null }),
        )
    }

    @Test
    fun `group messages print their name without a hash`() {
        val result = render(page(
            groupMessage(
                id = "G098ZY765",
                name = "mpdm-alice--bob-1",
                topic = "Group messaging with: @alice @bob",
                numMembers = 3,
                isMember = true,
            ),
        ))

        assertEquals(
            "G098ZY765  mpdm-alice--bob-1 — Group messaging with: @alice @bob (3 members) [private] [member]",
            result,
        )
    }

    @Test
    fun `marks conversations the signed-in user belongs to`() {
        val result = render(page(
            channel("C1", name = "general", isMember = true),
            channel("C2", name = "random"),
            directMessage("D1", peer = "U02ABCDEF", isMember = true),
        ))

        assertEquals("C1  #general [member]\nC2  #random\nD1  U02ABCDEF [member]", result)
    }

    @Test
    fun `member only keeps joined conversations before the limit applies`() = runBlocking {
        val result = renderChannelsList(
            limit = 2,
            filter = null,
            keepLine = ::isMemberChannelLine,
            emptyMessage = ::memberChannelsEmptyMessage,
        ) {
            page(
                channel("C1", name = "general", isMember = true),
                channel("C2", name = "random"),
                channel("C3", name = "private", isMember = true),
                channel("C4", name = "also-mine", isMember = true),
            )
        }

        assertEquals(
            "C1  #general [member]\nC3  #private [member]\n" +
                "… more channels not shown; use filter to narrow the search",
            result,
        )
    }

    @Test
    fun `member only combines with the keyword filter`() = runBlocking {
        val result = renderChannelsList(
            limit = 200,
            filter = "target",
            keepLine = ::isMemberChannelLine,
            emptyMessage = ::memberChannelsEmptyMessage,
        ) {
            page(
                channel("C1", name = "target", isMember = true),
                channel("C2", name = "target-other"),
                channel("C3", name = "rest", isMember = true),
                directMessage("D1", peer = "U02ABCDEF", isMember = true),
            )
        }

        assertEquals("C1  #target [member]", result)
    }

    @Test
    fun `member only reports when no joined conversation is left`() = runBlocking {
        val result = renderChannelsList(
            limit = 200,
            filter = null,
            keepLine = ::isMemberChannelLine,
            emptyMessage = ::memberChannelsEmptyMessage,
        ) {
            page(
                channel("C1", name = "general"),
                directMessage("D1", peer = "U02ABCDEF"),
            )
        }

        assertEquals("No channels you are a member of were found.", result)
    }

    @Test
    fun `member only reports a filter miss as a member-only miss`() = runBlocking {
        val result = renderChannelsList(
            limit = 200,
            filter = "target",
            keepLine = ::isMemberChannelLine,
            emptyMessage = ::memberChannelsEmptyMessage,
        ) {
            page(
                channel("C1", name = "general", isMember = true),
                channel("C2", name = "target-other"),
            )
        }

        assertEquals("No channels you are a member of matched the filter.", result)
    }

    private fun render(
        page: JsonObject,
        limit: Int = 200,
        filter: String? = null,
        userLabel: (String) -> String? = { null },
    ): String = runBlocking {
        renderChannelsList(limit = limit, filter = filter, userLabel = userLabel) { page }
    }

    private fun page(vararg channels: JsonObject, nextCursor: String? = null): JsonObject = buildJsonObject {
        put("channels", buildJsonArray { channels.forEach { add(it) } })
        if (nextCursor != null) {
            put("response_metadata", buildJsonObject { put("next_cursor", nextCursor) })
        }
    }

    private fun channel(
        id: String,
        name: String? = null,
        topic: String? = null,
        numMembers: Int? = null,
        isPrivate: Boolean = false,
        isShared: Boolean = false,
        isExtShared: Boolean = false,
        isMember: Boolean = false,
    ): JsonObject = buildJsonObject {
        put("id", id)
        name?.let { put("name", it) }
        topic?.let { put("topic", buildJsonObject { put("value", it) }) }
        numMembers?.let { put("num_members", it) }
        if (isPrivate) put("is_private", true)
        if (isShared) put("is_shared", true)
        if (isExtShared) put("is_ext_shared", true)
        if (isMember) put("is_member", true)
    }

    private fun directMessage(id: String, peer: String?, isMember: Boolean = false): JsonObject = buildJsonObject {
        put("id", id)
        put("is_im", true)
        peer?.let { put("user", it) }
        if (isMember) put("is_member", true)
    }

    private fun groupMessage(
        id: String,
        name: String,
        topic: String? = null,
        numMembers: Int? = null,
        isMember: Boolean = false,
    ): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        put("is_mpim", true)
        put("is_private", true)
        topic?.let { put("topic", buildJsonObject { put("value", it) }) }
        numMembers?.let { put("num_members", it) }
        if (isMember) put("is_member", true)
    }
}
