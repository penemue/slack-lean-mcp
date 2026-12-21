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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.milliseconds

class SessionKeepAliveTest {
    @Test
    fun `keeps pinging after a tick skipped for a missing session`() = runBlocking {
        val ticks = CountDownLatch(3)
        val calls = AtomicInteger()
        val logs = ConcurrentLinkedQueue<String>()
        val job = keepSlackSessionAlive(
            ping = {
                calls.incrementAndGet()
                ticks.countDown()
                throw SlackCredentialsUnavailable("no cached session")
            },
            log = { logs.add(it) },
            interval = 5.milliseconds,
        )

        assertTrue(ticks.await(5, TimeUnit.SECONDS), "keep-alive must keep ticking after a skipped tick")
        job.cancelAndJoin()

        assertTrue(calls.get() >= 3)
        assertTrue(logs.all { it.contains("keep-alive skipped") })
    }

    @Test
    fun `logs an unexpected failure and keeps the loop running`() = runBlocking {
        val ticks = CountDownLatch(2)
        val logs = ConcurrentLinkedQueue<String>()
        val job = keepSlackSessionAlive(
            ping = {
                ticks.countDown()
                error("network down")
            },
            log = { logs.add(it) },
            interval = 5.milliseconds,
        )

        assertTrue(ticks.await(5, TimeUnit.SECONDS), "keep-alive must survive a failed tick")
        job.cancelAndJoin()

        assertEquals(true, logs.any { it.contains("keep-alive failed: network down") })
    }
}
