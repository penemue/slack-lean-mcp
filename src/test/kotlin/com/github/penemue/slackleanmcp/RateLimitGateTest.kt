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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class RateLimitGateTest {
    private var now = 0L
    private val gate = RateLimitGate(nowMillis = { now })

    @Test
    fun `blocks only the limited method`() {
        gate.block("conversations.list", 30.seconds)

        assertEquals(30.seconds, gate.remaining("conversations.list"))
        assertEquals(Duration.ZERO, gate.remaining("search.messages"))
    }

    @Test
    fun `keeps the later deadline when calls overlap`() {
        gate.block("conversations.list", 30.seconds)
        gate.block("conversations.list", 5.seconds)

        assertEquals(30.seconds, gate.remaining("conversations.list"))
    }

    @Test
    fun `releases the method once the deadline passes`() {
        gate.block("conversations.list", 30.seconds)
        now = 30_000

        assertEquals(Duration.ZERO, gate.remaining("conversations.list"))
    }

    @Test
    fun `counts down as time passes`() {
        gate.block("users.list", 30.seconds)
        now = 10_000

        assertEquals(20.seconds, gate.remaining("users.list"))
    }

    @Test
    fun `a successful call clears the block`() {
        gate.block("users.list", 30.seconds)
        gate.clear("users.list")

        assertEquals(Duration.ZERO, gate.remaining("users.list"))
    }
}
