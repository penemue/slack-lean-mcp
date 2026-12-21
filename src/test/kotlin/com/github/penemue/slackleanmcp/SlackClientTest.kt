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
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.seconds

class SlackClientTest {
    @Test
    fun `prefers the Retry-After header over the response body`() {
        assertEquals(3.seconds, rateLimitDelayDuration("3", buildJsonObject { put("retry_after", 9) }))
    }

    @Test
    fun `falls back to the response body and then to the default delay`() {
        assertEquals(9.seconds, rateLimitDelayDuration(null, buildJsonObject { put("retry_after", 9) }))
        assertEquals(5.seconds, rateLimitDelayDuration(null, buildJsonObject { }))
        assertEquals(5.seconds, rateLimitDelayDuration("not a number", buildJsonObject { }))
    }

    @Test
    fun `treats a response without ok as a failure`() {
        assertTrue(isSlackSuccess(buildJsonObject { put("ok", true) }))
        assertFalse(isSlackSuccess(buildJsonObject { put("ok", false) }))
        assertFalse(isSlackSuccess(buildJsonObject { put("channels", 1) }))
        assertFalse(isSlackSuccess(buildJsonObject { put("ok", "true") }))
    }

    @Test
    fun `clamps the delay to a sensible range`() {
        assertEquals(1.seconds, rateLimitDelayDuration("0", buildJsonObject { }))
        assertEquals(60.seconds, rateLimitDelayDuration("3600", buildJsonObject { }))
    }

    @Test
    fun `callCached without a cached session fails without starting sign-in`() = runBlocking {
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

        assertFailsWith<SlackCredentialsUnavailable> { slack.callCached("auth.test") }
        assertEquals(0, signIns)
    }
}
