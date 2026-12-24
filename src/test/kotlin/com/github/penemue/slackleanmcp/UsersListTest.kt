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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class UsersListTest {
    @Test
    fun `renders a full profile without extra Slack fields`() {
        val user = buildJsonObject {
            put("id", "U02ABCDEF")
            put("name", "john.doe")
            put("real_name", "John Doe")
            put("tz", "America/New_York")
            put("profile", buildJsonObject {
                put("real_name", "Profile Name")
                put("title", "Frontend")
                put("image_512", "https://images.example.com/avatar.png")
            })
        }

        assertEquals("U02ABCDEF  John Doe (@john.doe) — Frontend", render(page(user)))
    }

    @Test
    fun `uses profile real name and username as fallbacks`() {
        val result = render(page(
            user("U1", name = "john", profileRealName = "John Profile"),
            user("U2", name = "fallback"),
            user("U3", realName = "Only Real", title = ""),
        ))

        assertEquals(
            "U1  John Profile (@john)\nU2  fallback (@fallback)\nU3  Only Real",
            result,
        )
    }

    @Test
    fun `marks bots app users and deleted users`() {
        val result = render(page(
            user("U1", name = "bot", realName = "Bot", isBot = true),
            user("U2", name = "app", realName = "App", isAppUser = true),
            user("U3", name = "gone", realName = "Gone", deleted = true),
        ))

        assertEquals(
            "U1  Bot (@bot) [bot]\nU2  App (@app) [bot]\nU3  Gone (@gone) [deleted]",
            result,
        )
    }

    @Test
    fun `filter matches Cyrillic names case insensitively`() {
        val result = render(page(
            user("U1", name = "ivan", realName = "Иван Петров"),
            user("U2", name = "john", realName = "John Smith"),
        ), filter = "иВаН")

        assertEquals("U1  Иван Петров (@ivan)", result)
    }

    @Test
    fun `filter matches identifiers usernames and titles`() {
        val page = page(user("U01", name = "john.doe", realName = "John Doe", title = "Frontend"))
        val line = "U01  John Doe (@john.doe) — Frontend"

        assertEquals(line, render(page, filter = "u01"))
        assertEquals(line, render(page, filter = "JOHN.DOE"))
        assertEquals(line, render(page, filter = "frontEND"))
    }

    @Test
    fun `limit caps output lines and reports users left in the page`() {
        val result = render(page(
            user("U1", name = "one", realName = "One"),
            user("U2", name = "two", realName = "Two"),
            user("U3", name = "three", realName = "Three"),
        ), limit = 2)

        assertEquals(
            "U1  One (@one)\nU2  Two (@two)\n… more users not shown; use filter to narrow the search",
            result,
        )
    }

    @Test
    fun `reports a next cursor without following it when there is no filter`() = runBlocking {
        var requests = 0
        val result = renderUsersList(limit = 200, filter = null) {
            requests++
            page(user("U1", name = "one", realName = "One"), nextCursor = "next")
        }

        assertEquals(1, requests)
        assertEquals(
            "U1  One (@one)\n… more users not shown; use filter to narrow the search",
            result,
        )
    }

    @Test
    fun `filtered search follows cursors until enough matches are found`() = runBlocking {
        val pages = mapOf<String?, JsonObject>(
            null to page(user("U1", name = "one", realName = "One"), nextCursor = "page-2"),
            "page-2" to page(user("U2", name = "two", realName = "Target Two"), nextCursor = "page-3"),
            "page-3" to page(user("U3", name = "three", realName = "Target Three")),
        )
        val requestedCursors = mutableListOf<String?>()

        val result = renderUsersList(limit = 2, filter = "target") { cursor ->
            requestedCursors += cursor
            pages.getValue(cursor)
        }

        assertEquals(listOf(null, "page-2", "page-3"), requestedCursors)
        assertEquals("U2  Target Two (@two)\nU3  Target Three (@three)", result)
    }

    @Test
    fun `filtered search reports the page limit and scanned user count`() = runBlocking {
        var requests = 0

        val result = renderUsersList(limit = 200, filter = "missing") {
            requests++
            page(
                user("U$requests", name = "user$requests", realName = "User $requests"),
                nextCursor = "page-${requests + 1}",
            )
        }

        assertEquals(50, requests)
        assertEquals(
            "No users matched the filter.\n" +
                "Search is incomplete: scanned 50 users across 50 pages; more users remain.",
            result,
        )
    }

    @Test
    fun `reports when no users match the filter`() {
        val result = render(page(user("U1", name = "one", realName = "One")), filter = "missing")

        assertEquals("No users matched the filter.", result)
    }

    @Test
    fun `directory labels combine the username with the real name`() {
        assertEquals("@john.doe (John Doe)", userDirectoryLabel(user("U1", name = "john.doe", realName = "John Doe")))
        assertEquals("@john", userDirectoryLabel(user("U2", name = "john", realName = "john")))
        assertEquals("@jane", userDirectoryLabel(user("U3", name = "jane")))
        assertEquals("Only Real", userDirectoryLabel(user("U4", realName = "Only Real")))
        assertEquals(null, userDirectoryLabel(user("U5")))
    }

    @Test
    fun `directory entries pair the user ID with its label`() {
        assertEquals(
            "U02ABCDEF" to "@john.doe (John Doe)",
            userLabelEntry(user("U02ABCDEF", name = "john.doe", realName = "John Doe")),
        )
        assertEquals(null, userLabelEntry(user("U1")))
        assertEquals(null, userLabelEntry(buildJsonObject { put("name", "nameless") }))
    }

    private fun render(page: JsonObject, limit: Int = 200, filter: String? = null): String = runBlocking {
        renderUsersList(limit = limit, filter = filter) { page }
    }

    private fun page(vararg users: JsonObject, nextCursor: String? = null): JsonObject = buildJsonObject {
        put("members", buildJsonArray { users.forEach { add(it) } })
        if (nextCursor != null) {
            put("response_metadata", buildJsonObject { put("next_cursor", nextCursor) })
        }
    }

    private fun user(
        id: String,
        name: String? = null,
        realName: String? = null,
        profileRealName: String? = null,
        title: String? = null,
        isBot: Boolean = false,
        isAppUser: Boolean = false,
        deleted: Boolean = false,
    ): JsonObject = buildJsonObject {
        put("id", id)
        name?.let { put("name", it) }
        realName?.let { put("real_name", it) }
        if (profileRealName != null || title != null) {
            put("profile", buildJsonObject {
                profileRealName?.let { put("real_name", it) }
                title?.let { put("title", it) }
            })
        }
        if (isBot) put("is_bot", true)
        if (isAppUser) put("is_app_user", true)
        if (deleted) put("deleted", true)
    }
}
