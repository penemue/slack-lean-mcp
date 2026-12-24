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
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class MessagesTest {
    @Test
    fun `history renders a regular message on one line`() {
        val result = renderConversationHistory(history(message(text = "Hello")))

        assertEquals("0.000000  U02ABCDEF  1970-01-01T00:00:00Z  Hello", result)
    }

    @Test
    fun `message text escapes line breaks`() {
        val result = renderConversationHistory(history(message(text = "First\r\nSecond\nThird")))

        assertEquals("0.000000  U02ABCDEF  1970-01-01T00:00:00Z  First\\nSecond\\nThird", result)
    }

    @Test
    fun `message text is truncated after 2000 characters`() {
        val result = renderConversationHistory(history(message(text = "x".repeat(2001))))

        assertEquals(
            "0.000000  U02ABCDEF  1970-01-01T00:00:00Z  " + "x".repeat(2000) + "… [truncated]",
            result,
        )
    }

    @Test
    fun `block only message extracts section context and rich text`() {
        val message = message(text = "") {
            put("blocks", buildJsonArray {
                add(buildJsonObject {
                    put("type", "section")
                    put("text", buildJsonObject {
                        put("type", "mrkdwn")
                        put("text", "Block text")
                    })
                })
                add(buildJsonObject {
                    put("type", "context")
                    put("elements", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "mrkdwn")
                            put("text", "Context text")
                        })
                    })
                })
                add(buildJsonObject {
                    put("type", "rich_text")
                    put("elements", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "rich_text_section")
                            put("elements", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", "Rich text")
                                })
                            })
                        })
                    })
                })
            })
        }

        val result = renderConversationHistory(history(message))

        assertEquals(
            "0.000000  U02ABCDEF  1970-01-01T00:00:00Z  Block text | Context text | Rich text",
            result,
        )
    }

    @Test
    fun `attachment only message extracts text without duplicating fallback`() {
        val message = message(text = "") {
            put("attachments", buildJsonArray {
                add(buildJsonObject {
                    put("pretext", "Pretext")
                    put("title", "Attachment title")
                    put("text", "Attachment body")
                    put("fallback", "Attachment body")
                })
                add(buildJsonObject { put("fallback", "Second fallback") })
            })
        }

        val result = renderConversationHistory(history(message))

        assertEquals(
            "0.000000  U02ABCDEF  1970-01-01T00:00:00Z  " +
                "Pretext | Attachment title | Attachment body | Second fallback",
            result,
        )
    }

    @Test
    fun `unrepresentable structured content points to full detail`() {
        val message = message(text = "") {
            put("blocks", buildJsonArray {
                add(buildJsonObject { put("type", "divider") })
            })
        }

        val result = renderConversationHistory(history(message))

        assertEquals(
            "0.000000  U02ABCDEF  1970-01-01T00:00:00Z  [non-text content; use detail=full]",
            result,
        )
    }

    @Test
    fun `files are listed by names and types with a remainder count`() {
        val message = message(text = "Files") {
            put("files", buildJsonArray {
                add(buildJsonObject {
                    put("name", "a.pdf")
                    put("filetype", "pdf")
                    put("url_private", "https://files.example.com/signed-a")
                })
                add(buildJsonObject {
                    put("name", "b.png")
                    put("filetype", "png")
                })
                add(buildJsonObject {
                    put("name", "c.txt")
                    put("filetype", "txt")
                })
                add(buildJsonObject {
                    put("name", "d.zip")
                    put("filetype", "zip")
                })
            })
        }

        val result = renderConversationHistory(history(message))

        assertEquals(
            "0.000000  U02ABCDEF  1970-01-01T00:00:00Z  Files " +
                "[files: a.pdf (pdf), b.png (png), c.txt (txt) +1 more]",
            result,
        )
    }

    @Test
    fun `reactions omit user lists`() {
        val message = message(text = "Thanks") {
            put("reactions", buildJsonArray {
                add(buildJsonObject {
                    put("name", "👍")
                    put("count", 3)
                    put("users", buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive("U999"))
                    })
                })
                add(buildJsonObject {
                    put("name", "✅")
                    put("count", 1)
                })
            })
        }

        val result = renderConversationHistory(history(message))

        assertEquals("0.000000  U02ABCDEF  1970-01-01T00:00:00Z  Thanks [👍×3, ✅×1]", result)
    }

    @Test
    fun `edited bot and subtype markers use bot profile author fallback`() {
        val message = message(text = "Deployed", user = null) {
            put("bot_id", "B01")
            put("subtype", "bot_message")
            put("edited", buildJsonObject { put("ts", "2.000000") })
            put("bot_profile", buildJsonObject { put("name", "Deploy Bot") })
        }

        val result = renderConversationHistory(history(message))

        assertEquals(
            "0.000000  Deploy Bot  1970-01-01T00:00:00Z  Deployed " +
                "[edited] [bot] [subtype: bot_message]",
            result,
        )
    }

    @Test
    fun `history marks thread roots with reply counts`() {
        val message = message(text = "Root") {
            put("reply_count", 4)
            put("reply_users", buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive("U999"))
            })
        }

        val result = renderConversationHistory(history(message))

        assertEquals("0.000000  U02ABCDEF  1970-01-01T00:00:00Z  Root [thread: 4 replies]", result)
    }

    @Test
    fun `replies render root once and subsequent messages as replies`() {
        val page = history(
            message(text = "Root"),
            message(ts = "1.000000", text = "First reply"),
            message(text = "Duplicated root"),
        )

        val result = renderConversationReplies(page)

        assertEquals(
            "ROOT  0.000000  U02ABCDEF  1970-01-01T00:00:00Z  Root\n" +
                "  ↳   1.000000  U02ABCDEF  1970-01-01T00:00:01Z  First reply",
            result,
        )
    }

    @Test
    fun `replies keep the requested root when a cursor page omits it`() {
        val page = history(
            message(ts = "1.000000", text = "First reply"),
            message(ts = "2.000000", text = "Second reply"),
        )

        val result = renderConversationReplies(page, rootTs = "0.000000")

        assertEquals(
            "  ↳   1.000000  U02ABCDEF  1970-01-01T00:00:01Z  First reply\n" +
                "  ↳   2.000000  U02ABCDEF  1970-01-01T00:00:02Z  Second reply",
            result,
        )
    }

    @Test
    fun `empty history page has an explicit result`() {
        assertEquals("No messages found.", renderConversationHistory(history()))
        assertEquals("No messages found.", renderConversationReplies(history()))
    }

    @Test
    fun `history exposes the real next cursor without following it`() {
        val page = buildJsonObject {
            put("messages", buildJsonArray { add(message(text = "Hello")) })
            put("response_metadata", buildJsonObject { put("next_cursor", "cursor-2") })
        }

        val result = renderConversationHistory(page)

        assertEquals(
            "0.000000  U02ABCDEF  1970-01-01T00:00:00Z  Hello\n" +
                "More messages available; pass cursor=cursor-2",
            result,
        )
    }

    @Test
    fun `has more without a cursor does not invent one`() {
        val page = buildJsonObject {
            put("messages", buildJsonArray { add(message(text = "Hello")) })
            put("has_more", true)
        }

        val result = renderConversationHistory(page)

        assertEquals(
            "0.000000  U02ABCDEF  1970-01-01T00:00:00Z  Hello\n" +
                "More messages available, but Slack returned no cursor.",
            result,
        )
    }

    @Test
    fun `search renders totals paging permalinks and the next page hint`() {
        val page = searchPage(
            total = 12,
            pageNumber = 1,
            pages = 3,
            matches = listOf(searchMatch(text = "Found text")),
        )

        val result = renderMessageSearch(page)

        assertEquals(
            "Total: 12; page 1 of 3\n" +
                "Summary: 1 on this page; channels C012AB3CD (1); dates 1970-01-01\n" +
                "C012AB3CD  #example  0.000000  U02ABCDEF  1970-01-01T00:00:00Z  Found text\n" +
                "More results available; pass page=2",
            result,
        )
    }

    @Test
    fun `search summary counts matches per channel and gives the date range`() {
        val matches = listOf(
            searchMatch(text = "a", ts = "1712345678.000000", channel = "C1"),
            searchMatch(text = "b", ts = "1712000000.000000", channel = "C2"),
            searchMatch(text = "c", ts = "1712100000.000000", channel = "C1"),
        )

        val summary = renderMessageSearch(searchPage(total = 3, matches = matches)).lines()[1]

        assertEquals("Summary: 3 on this page; channels C1 (2), C2 (1); dates 2024-04-01..2024-04-05", summary)
    }

    @Test
    fun `search matches are cut to a few hundred characters`() {
        val long = "y".repeat(1000)
        val result = renderMessageSearch(searchPage(matches = listOf(searchMatch(text = long))))

        assertTrue(result.contains("y".repeat(400) + "… [truncated]"))
        assertFalse(result.contains("y".repeat(401)))
    }

    @Test
    fun `search applies block fallback and omits surrounding messages`() {
        val match = searchMatch(text = "") {
            put("blocks", buildJsonArray {
                add(buildJsonObject {
                    put("type", "section")
                    put("text", buildJsonObject { put("text", "Block match") })
                })
            })
            put("previous", buildJsonObject { put("text", "Previous context") })
            put("previous_2", buildJsonObject { put("text", "Older context") })
        }

        val result = renderMessageSearch(searchPage(matches = listOf(match)))

        assertEquals(
            "Total: 1; page 1 of 1\n" +
                "Summary: 1 on this page; channels C012AB3CD (1); dates 1970-01-01\n" +
                "C012AB3CD  #example  0.000000  U02ABCDEF  1970-01-01T00:00:00Z  Block match",
            result,
        )
    }

    @Test
    fun `empty search still reports its paging position`() {
        val result = renderMessageSearch(searchPage(total = 0, matches = emptyList()))

        assertEquals("Total: 0; page 1 of 1\nNo results found.", result)
    }

    @Test
    fun `exact history lookup renders the requested message`() {
        val raw = """{"ok":true,"messages":[{"ts":"1712345678.123456","user":"U02ABCDEF","text":"Exact"}]}"""

        val result = renderExactHistoryMessage(
            MessageDetail.COMPACT,
            raw,
            "C012AB3CD",
            "1712345678.123456",
        )

        assertEquals(
            "1712345678.123456  U02ABCDEF  2024-04-05T19:34:38Z  Exact",
            result,
        )
    }

    @Test
    fun `exact history lookup preserves full detail on a match`() {
        val raw = """{"ok":true,"messages":[{"ts":"0.000000","text":"Exact"}]}"""

        val result = renderExactHistoryMessage(MessageDetail.FULL, raw, "C012AB3CD", "0.000000")

        assertSame(raw, result)
    }

    @Test
    fun `exact history lookup rejects a nearest older message in both detail modes`() {
        val raw = """{"ok":true,"messages":[{"ts":"1712345600.000000","text":"Older"}]}"""
        val expected = "Message 1712345678.123456 was not found in channel C012AB3CD."

        assertEquals(
            expected,
            renderExactHistoryMessage(MessageDetail.COMPACT, raw, "C012AB3CD", "1712345678.123456"),
        )
        assertEquals(
            expected,
            renderExactHistoryMessage(MessageDetail.FULL, raw, "C012AB3CD", "1712345678.123456"),
        )
    }

    @Test
    fun `exact history lookup reports an empty response`() {
        val result = renderExactHistoryMessage(
            MessageDetail.COMPACT,
            """{"ok":true,"messages":[]}""",
            "C012AB3CD",
            "1712345678.123456",
        )

        assertEquals("Message 1712345678.123456 was not found in channel C012AB3CD.", result)
    }

    @Test
    fun `full detail returns the original response unchanged`() {
        val raw = """{"ok":true,"messages":[{"ts":"0.000000","text":"Hello"}]}"""

        val result = renderMessageResponse(MessageDetail.FULL, raw) {
            error("Full detail must not invoke the compact renderer")
        }

        assertSame(raw, result)
    }

    @Test
    fun `detail defaults to compact and rejects unknown values`() {
        assertEquals(MessageDetail.COMPACT, messageDetail(null))
        assertEquals(MessageDetail.COMPACT, messageDetail(""))
        assertEquals(MessageDetail.COMPACT, messageDetail("COMPACT"))
        assertEquals(MessageDetail.FULL, messageDetail("full"))
        val error = assertFailsWith<IllegalArgumentException> { messageDetail("verbose") }
        assertEquals("detail must be 'compact' or 'full'", error.message)
    }

    @Test
    fun `history lists resolved authors once in first-appearance order`() {
        val page = history(
            message(ts = "1.000000", text = "One", user = "U09XYZ123"),
            message(ts = "2.000000", text = "Two"),
            message(ts = "3.000000", text = "Three", user = "U09XYZ123"),
        )

        val result = renderConversationHistory(page) { id ->
            when (id) {
                "U09XYZ123" -> "@jane (Jane Roe)"
                "U02ABCDEF" -> "@john.doe (John Doe)"
                else -> null
            }
        }

        assertEquals(
            "Authors: U09XYZ123 = @jane (Jane Roe); U02ABCDEF = @john.doe (John Doe)",
            result.lines().last(),
        )
        assertEquals(1, result.lines().count { it.startsWith("Authors: ") })
    }

    @Test
    fun `history omits the legend when no author resolves`() {
        val page = history(message(text = "Hello"))

        assertEquals(
            "0.000000  U02ABCDEF  1970-01-01T00:00:00Z  Hello",
            renderConversationHistory(page) { null },
        )
    }

    @Test
    fun `history keeps the pagination line after the legend`() {
        val page = buildJsonObject {
            put("messages", buildJsonArray { add(message(text = "Hello")) })
            put("has_more", true)
            put("response_metadata", buildJsonObject { put("next_cursor", "cursor-2") })
        }

        val result = renderConversationHistory(page) { "@john.doe (John Doe)" }

        assertEquals("More messages available; pass cursor=cursor-2", result.lines().last())
        assertEquals("Authors: U02ABCDEF = @john.doe (John Doe)", result.lines()[result.lines().size - 2])
    }

    @Test
    fun `history keeps bot authors out of the legend`() {
        val bot = message(text = "Build is green", user = null) {
            put("username", "Buildbot")
            put("subtype", "bot_message")
        }
        val page = history(bot, message(ts = "2.000000", text = "Hello"))

        val result = renderConversationHistory(page) { id ->
            if (id == "U02ABCDEF") "@john.doe (John Doe)" else null
        }

        assertEquals("Authors: U02ABCDEF = @john.doe (John Doe)", result.lines().last())
    }

    @Test
    fun `replies print the legend after the thread`() {
        val page = history(
            message(ts = "1.000000", text = "Root"),
            message(ts = "2.000000", text = "Reply", user = "U09XYZ123"),
        )

        val result = renderConversationReplies(page) { id -> if (id == "U09XYZ123") "@jane" else null }

        assertEquals("Authors: U09XYZ123 = @jane", result.lines().last())
    }

    @Test
    fun `search prints the legend before the next page hint`() {
        val page = searchPage(
            total = 20,
            pageNumber = 1,
            pages = 2,
            matches = listOf(searchMatch(text = "Hello")),
        )

        val result = renderMessageSearch(page) { "@john.doe (John Doe)" }

        assertEquals("More results available; pass page=2", result.lines().last())
        assertEquals("Authors: U02ABCDEF = @john.doe (John Doe)", result.lines()[result.lines().size - 2])
    }

    private fun message(
        ts: String = "0.000000",
        text: String? = null,
        user: String? = "U02ABCDEF",
        extra: JsonObjectBuilder.() -> Unit = {},
    ): JsonObject = buildJsonObject {
        put("ts", ts)
        text?.let { put("text", it) }
        user?.let { put("user", it) }
        extra()
    }

    private fun history(vararg messages: JsonObject): JsonObject = buildJsonObject {
        put("messages", buildJsonArray { messages.forEach { add(it) } })
    }

    private fun searchMatch(
        text: String?,
        ts: String = "0.000000",
        channel: String = "C012AB3CD",
        extra: JsonObjectBuilder.() -> Unit = {},
    ): JsonObject = buildJsonObject {
        put("channel", buildJsonObject {
            put("id", channel)
            put("name", "example")
        })
        put("ts", ts)
        put("user", "U02ABCDEF")
        text?.let { put("text", it) }
        put("permalink", "https://your-workspace.slack.com/archives/C012AB3CD/p1712345678123456")
        extra()
    }

    private fun searchPage(
        total: Int = 1,
        pageNumber: Int = 1,
        pages: Int = 1,
        matches: List<JsonObject>,
    ): JsonObject = buildJsonObject {
        put("messages", buildJsonObject {
            put("total", total)
            put("paging", buildJsonObject {
                put("count", 20)
                put("total", total)
                put("page", pageNumber)
                put("pages", pages)
            })
            put("matches", buildJsonArray { matches.forEach { add(it) } })
        })
    }
}
