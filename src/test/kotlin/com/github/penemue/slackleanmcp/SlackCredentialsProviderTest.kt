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

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SlackCredentialsProviderTest {
    @Test
    fun `first get waits for saved session instead of returning sign-in required`() {
        val expected = SlackCredentials("xoxc-test", "d=test")
        val provider = ChromeSlackCredentialsProvider("workspace.slack.com") {
            Thread.sleep(150)
            expected
        }
        provider.use {
            assertEquals(expected, provider.get())
        }
    }

    @Test
    fun `next get retries a failed sign in and returns credentials`() {
        val expected = SlackCredentials("xoxc-recovered", "d=recovered")
        var attempts = 0
        val provider = ChromeSlackCredentialsProvider("workspace.slack.com") {
            if (++attempts == 1) error("first attempt failed")
            expected
        }
        provider.use {
            assertFailsWith<IllegalStateException> { provider.get() }
            assertEquals(expected, provider.get())
            assertEquals(2, attempts)
        }
    }

    @Test
    fun `warm up starts session loading without waiting for it`() {
        val started = CountDownLatch(1)
        val provider = ChromeSlackCredentialsProvider("workspace.slack.com") {
            started.countDown()
            SlackCredentials("xoxc-test", "d=test")
        }
        provider.use {
            provider.warmUp()
            assertTrue(started.await(2, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `cached returns null without starting a sign-in`() {
        var signIns = 0
        val provider = ChromeSlackCredentialsProvider("workspace.slack.com") {
            signIns++
            SlackCredentials("xoxc-test", "d=test")
        }
        provider.use {
            assertNull(provider.cached())
            assertEquals(0, signIns)
        }
    }

    @Test
    fun `cached returns the session loaded by get`() {
        val expected = SlackCredentials("xoxc-test", "d=test")
        val provider = ChromeSlackCredentialsProvider("workspace.slack.com") { expected }
        provider.use {
            assertEquals(expected, provider.get())
            assertEquals(expected, provider.cached())
        }
    }

    @Test
    fun `cached returns null again after invalidate`() {
        var signIns = 0
        val provider = ChromeSlackCredentialsProvider("workspace.slack.com") {
            signIns++
            SlackCredentials("xoxc-test", "d=test")
        }
        provider.use {
            provider.get()
            provider.invalidate()
            assertNull(provider.cached())
            assertEquals(1, signIns)
        }
    }

    @Test
    fun `concurrent get calls wait for the automatic provider in parallel`() {
        val expected = SlackCredentials("xoxc-test", "d=test")
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val automatic = object : SlackCredentialsProvider {
            override fun get(): SlackCredentials {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                return expected
            }

            override fun cached(): SlackCredentials? = null

            override fun invalidate() = Unit
        }
        val provider = EnvFallbackSlackCredentialsProvider(automatic, emptyMap())
        val pool = Executors.newFixedThreadPool(2)
        try {
            val results = (1..2).map { pool.submit<SlackCredentials> { provider.get() } }
            assertTrue(entered.await(2, TimeUnit.SECONDS), "concurrent get calls must not be serialized")
            release.countDown()
            results.forEach { assertEquals(expected, it.get(5, TimeUnit.SECONDS)) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `falls back to environment credentials when Chrome sign-in fails`() {
        val expected = SlackCredentials("xoxc-env", "d=env")
        val failing = object : SlackCredentialsProvider {
            override fun get(): SlackCredentials = error("chrome sign-in failed")

            override fun cached(): SlackCredentials? = null

            override fun invalidate() = Unit
        }
        val provider = EnvFallbackSlackCredentialsProvider(
            failing,
            mapOf("SLACK_XOXC_TOKEN" to "xoxc-env", "SLACK_COOKIE" to "d=env"),
        )
        assertEquals(expected, provider.get())
    }

    @Test
    fun `chrome failure is rethrown when no environment credentials are set`() {
        val failing = object : SlackCredentialsProvider {
            override fun get(): SlackCredentials = error("chrome sign-in failed")

            override fun cached(): SlackCredentials? = null

            override fun invalidate() = Unit
        }
        assertFailsWith<IllegalStateException> {
            EnvFallbackSlackCredentialsProvider(failing, emptyMap()).get()
        }
    }

    @Test
    fun `rejected environment credentials are not reused after invalidate`() {
        val failing = object : SlackCredentialsProvider {
            override fun get(): SlackCredentials = error("chrome sign-in failed")

            override fun cached(): SlackCredentials? = null

            override fun invalidate() = Unit
        }
        val provider = EnvFallbackSlackCredentialsProvider(
            failing,
            mapOf("SLACK_XOXC_TOKEN" to "xoxc-env", "SLACK_COOKIE" to "d=env"),
        )
        assertEquals(SlackCredentials("xoxc-env", "d=env"), provider.get())
        provider.invalidate()
        assertFailsWith<IllegalStateException> { provider.get() }
    }

    @Test
    fun `environment fallback cached never calls the automatic sign-in`() {
        var automaticCalls = 0
        val automatic = object : SlackCredentialsProvider {
            override fun get(): SlackCredentials {
                automaticCalls++
                error("sign-in must not start")
            }

            override fun cached(): SlackCredentials? = null

            override fun invalidate() = Unit
        }
        val withEnv = EnvFallbackSlackCredentialsProvider(
            automatic,
            mapOf("SLACK_XOXC_TOKEN" to "xoxc-env", "SLACK_COOKIE" to "d=env"),
        )
        assertEquals(SlackCredentials("xoxc-env", "d=env"), withEnv.cached())
        assertNull(EnvFallbackSlackCredentialsProvider(automatic, emptyMap()).cached())
        assertEquals(0, automaticCalls)
    }
}
