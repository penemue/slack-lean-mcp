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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

class ChannelMembersTest {
    @Test
    fun `renders members with the cached user labels`() {
        val result = renderChannelMembers(
            page("U02ABCDEF", "U09XYZ123"),
            limit = 50,
            userLabel = { id -> labels[id] },
        )

        assertEquals(
            "U02ABCDEF  @john.doe (John Doe)\nU09XYZ123  @jane.roe (Jane Roe)",
            result,
        )
    }

    @Test
    fun `falls back to the user ID without a cached label`() {
        val result = renderChannelMembers(page("U02ABCDEF", "U04UNKNOWN"), limit = 50) { id ->
            labels[id]
        }

        assertEquals("U02ABCDEF  @john.doe (John Doe)\nU04UNKNOWN", result)
    }

    @Test
    fun `prints the next page hint when Slack returns a cursor`() {
        val result = renderChannelMembers(
            page("U02ABCDEF", nextCursor = "dXNlcjpVMDYx"),
            limit = 50,
            userLabel = { id -> labels[id] },
        )

        assertEquals(
            "U02ABCDEF  @john.doe (John Doe)\nMore members available; pass cursor=dXNlcjpVMDYx",
            result,
        )
    }

    @Test
    fun `drops members past the limit and reports the remainder`() {
        val result = renderChannelMembers(
            page("U02ABCDEF", "U09XYZ123", "U03GHIJKL"),
            limit = 1,
            userLabel = { id -> labels[id] },
        )

        assertEquals(
            "U02ABCDEF  @john.doe (John Doe)\n" +
                "… 2 more members not shown; raise limit to see them",
            result,
        )
    }

    @Test
    fun `keeps the next page hint after the remainder note`() {
        val result = renderChannelMembers(
            page("U02ABCDEF", "U09XYZ123", nextCursor = "dXNlcjpVMDYx"),
            limit = 1,
            userLabel = { id -> labels[id] },
        )

        assertEquals(
            "U02ABCDEF  @john.doe (John Doe)\n" +
                "… 1 more members not shown; raise limit to see them\n" +
                "More members available; pass cursor=dXNlcjpVMDYx",
            result,
        )
    }

    @Test
    fun `reports when the channel has no members`() {
        assertEquals(NO_MEMBERS_MESSAGE, renderChannelMembers(page(), limit = 50))
    }

    @Test
    fun `full detail returns the response unchanged`() {
        val raw = """{"ok":true,"members":["U02ABCDEF"]}"""

        val result = renderMessageResponse(MessageDetail.FULL, raw) { page ->
            renderChannelMembers(page, limit = 50)
        }

        assertEquals(raw, result)
    }

    private val labels = mapOf(
        "U02ABCDEF" to "@john.doe (John Doe)",
        "U09XYZ123" to "@jane.roe (Jane Roe)",
    )

    private fun page(vararg members: String, nextCursor: String? = null): JsonObject = buildJsonObject {
        putJsonArray("members") { members.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
        if (nextCursor != null) {
            put("response_metadata", buildJsonObject { put("next_cursor", nextCursor) })
        }
    }
}
