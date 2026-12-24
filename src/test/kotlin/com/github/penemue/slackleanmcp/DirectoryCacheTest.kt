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

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class DirectoryCacheTest {
    private fun page(names: List<String>, cursor: String? = null): JsonObject = buildJsonObject {
        put(
            "channels",
            buildJsonArray {
                names.forEach { name ->
                    add(buildJsonObject { put("name", name) })
                }
            },
        )
        put("response_metadata", buildJsonObject { if (cursor != null) put("next_cursor", cursor) })
    }

    @Test
    fun `refresh interval falls back to the default when unset`() {
        assertEquals(30.minutes, directoryRefreshInterval(null))
        assertEquals(30.minutes, directoryRefreshInterval("  "))
    }

    @Test
    fun `refresh interval is read from minutes`() {
        assertEquals(5.minutes, directoryRefreshInterval("5"))
        assertEquals(120.minutes, directoryRefreshInterval(" 120 "))
    }

    @Test
    fun `refresh interval rejects a non-positive or non-numeric value`() {
        assertFailsWith<IllegalArgumentException> { directoryRefreshInterval("0") }
        assertFailsWith<IllegalArgumentException> { directoryRefreshInterval("soon") }
    }

    @Test
    fun `starts empty so callers fall back to the live scan`() {
        val cache = DirectoryCache("channels", { page(emptyList()) }, { it.str("name") ?: "" })

        assertNull(cache.snapshot())
    }

    @Test
    fun `collects every page before publishing the snapshot`() = runBlocking {
        val cursors = mutableListOf<String?>()
        val cache = DirectoryCache(
            itemsKey = "channels",
            fetchPage = { cursor ->
                cursors += cursor
                if (cursor == null) page(listOf("general"), cursor = "next") else page(listOf("random"))
            },
            format = { it.str("name") ?: "" },
            pagePause = 1.seconds,
        )

        cache.refresh()

        assertEquals(listOf(null, "next"), cursors)
        assertEquals(listOf("general", "random"), cache.snapshot()?.lines)
    }

    @Test
    fun `collects lookup entries alongside the lines`() = runBlocking {
        val cache = DirectoryCache(
            itemsKey = "members",
            fetchPage = { cursor ->
                if (cursor == null) {
                    membersPage(listOf("U1" to "john"), cursor = "next")
                } else {
                    membersPage(listOf("U2" to "jane"))
                }
            },
            format = { it.str("name") ?: "" },
            entryOf = { user -> user.str("id")?.let { id -> id to (user.str("name") ?: id) } },
            pagePause = 1.seconds,
        )

        assertNull(cache.entry("U1"))

        cache.refresh()

        assertEquals(listOf("john", "jane"), cache.snapshot()?.lines)
        assertEquals("john", cache.entry("U1"))
        assertEquals("jane", cache.entry("U2"))
        assertNull(cache.entry("U3"))
    }

    private fun membersPage(users: List<Pair<String, String>>, cursor: String? = null): JsonObject = buildJsonObject {
        put(
            "members",
            buildJsonArray {
                users.forEach { (id, name) ->
                    add(buildJsonObject {
                        put("id", id)
                        put("name", name)
                    })
                }
            },
        )
        put("response_metadata", buildJsonObject { if (cursor != null) put("next_cursor", cursor) })
    }

    @Test
    fun `keeps the previous snapshot when a refresh fails`() = runBlocking {
        var fail = false
        val cache = DirectoryCache(
            itemsKey = "channels",
            fetchPage = {
                if (fail) error("ratelimited") else page(listOf("general"))
            },
            format = { it.str("name") ?: "" },
        )

        cache.refresh()
        fail = true

        val failure = runCatching { cache.refresh() }.exceptionOrNull()

        assertNotNull(failure)
        assertEquals(listOf("general"), cache.snapshot()?.lines)
    }

    @Test
    fun `filters cached lines and reports how old the snapshot is`() {
        val result = renderCachedList(
            lines = listOf("#climbing", "#general"),
            limit = 20,
            filter = "climb",
            noun = "channels",
            snapshotAge = 3.seconds + 4.seconds,
        )

        assertEquals("#climbing\nCached channels refreshed 0 minutes ago", result)
    }

    @Test
    fun `caps cached matches at limit and reports the remainder`() {
        val result = renderCachedList(
            lines = listOf("#climb1", "#climb2", "#climb3"),
            limit = 1,
            filter = "climb",
            noun = "channels",
            snapshotAge = 0.seconds,
        )

        assertTrue("#climb1" in result)
        assertTrue("2 more channels matched" in result)
    }

    @Test
    fun `reports when the cache has no match`() {
        val result = renderCachedList(
            lines = listOf("#general"),
            limit = 20,
            filter = "climb",
            noun = "channels",
            snapshotAge = 0.seconds,
        )

        assertEquals("No channels matched the filter.", result)
    }

    @Test
    fun `batch filters return the union of cached matches once`() {
        val result = renderCachedList(
            lines = listOf("#climbing", "#boulder", "#general"),
            limit = 20,
            filter = null,
            noun = "channels",
            snapshotAge = 2.seconds,
            filters = listOf("climb", "BOULDER", "climb"),
        )

        assertEquals("#climbing\n#boulder\nCached channels refreshed 0 minutes ago", result)
    }

    @Test
    fun `batch filters report the plural when nothing matches`() {
        val result = renderCachedList(
            lines = listOf("#general"),
            limit = 20,
            filter = null,
            noun = "channels",
            snapshotAge = 0.seconds,
            filters = listOf("climb", "boulder"),
        )

        assertEquals("No channels matched the filters.", result)
    }

    @Test
    fun `merged snapshots keep the snapshot order and report the oldest build time`() {
        val channels = DirectoryCache.Snapshot(listOf("#general"), builtAtMillis = 5_000)
        val directMessages = DirectoryCache.Snapshot(listOf("D012AB3CD  @john.doe"), builtAtMillis = 1_000)

        val merged = mergeSnapshots(listOf(channels, directMessages))

        assertEquals(listOf("#general", "D012AB3CD  @john.doe"), merged.lines)
        assertEquals(1_000, merged.builtAtMillis)
    }

    @Test
    fun `merging one snapshot returns it unchanged`() {
        val snapshot = DirectoryCache.Snapshot(listOf("#general"), builtAtMillis = 5_000)

        assertEquals(snapshot, mergeSnapshots(listOf(snapshot)))
    }

    @Test
    fun `member only filters cached lines before the limit applies`() {
        val result = renderCachedList(
            lines = listOf("C1  #general [member]", "C2  #random", "C3  #mine [member]"),
            limit = 1,
            filter = null,
            noun = "channels",
            snapshotAge = 0.seconds,
            keepLine = ::isMemberChannelLine,
            emptyMessage = ::memberChannelsEmptyMessage,
        )

        assertEquals(
            "C1  #general [member]\n" +
                "… 1 more channels matched; narrow the filter or raise limit\n" +
                "Cached channels refreshed 0 minutes ago",
            result,
        )
    }

    @Test
    fun `member only reports when the cached list has no joined conversation`() {
        val result = renderCachedList(
            lines = listOf("C2  #random"),
            limit = 20,
            filter = null,
            noun = "channels",
            snapshotAge = 0.seconds,
            keepLine = ::isMemberChannelLine,
            emptyMessage = ::memberChannelsEmptyMessage,
        )

        assertEquals("No channels you are a member of were found.", result)
    }

    @Test
    fun `member only reports a filter miss as a member-only miss`() {
        val result = renderCachedList(
            lines = listOf("C1  #general [member]", "C2  #target"),
            limit = 20,
            filter = "target",
            noun = "channels",
            snapshotAge = 0.seconds,
            keepLine = ::isMemberChannelLine,
            emptyMessage = ::memberChannelsEmptyMessage,
        )

        assertEquals("No channels you are a member of matched the filter.", result)
    }

    @Test
    fun `merging no snapshots is rejected`() {
        assertFailsWith<IllegalArgumentException> { mergeSnapshots(emptyList()) }
    }

    @Test
    fun `background refresh skips ticks without a cached session and never starts sign-in`() {
        var signIns = 0
        val provider = object : SlackCredentialsProvider {
            override fun get(): SlackCredentials {
                signIns++
                error("sign-in must not start")
            }

            override fun cached(): SlackCredentials? = null

            override fun invalidate() = Unit
        }
        val slack = SlackClient(provider, "workspace.slack.com")
        val attempts = CountDownLatch(2)
        val logs = ConcurrentLinkedQueue<String>()
        val cache = DirectoryCache(
            itemsKey = "channels",
            fetchPage = {
                attempts.countDown()
                slack.callCached("conversations.list")
                page(emptyList())
            },
            format = { it.str("name") ?: "" },
        )

        runBlocking {
            val job = refreshDirectories(
                caches = listOf(cache),
                log = { logs.add(it) },
                refreshInterval = 20.milliseconds,
                retryDelay = 1.hours,
            )
            // A retry delay of one hour would never reach the second attempt, so this proves the regular interval is used.
            assertTrue(attempts.await(5, TimeUnit.SECONDS), "skipped ticks must wait for the regular interval")
            job.cancelAndJoin()
        }

        assertEquals(0, signIns)
        assertTrue(logs.isNotEmpty())
        assertTrue(logs.all { it.contains("skipped") })
    }
}
