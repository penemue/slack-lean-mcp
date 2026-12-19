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

import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class SlackSignInStateTest {
    @Test
    fun `selects configured workspace instead of arbitrary first page`() {
        val targets = targets(
            "2fa" to "https://slack.com/signin",
            "workspace" to "https://acme.slack.com/client/T123",
        )
        assertEquals("workspace", slackPageTarget(targets, "acme.slack.com"))
    }

    @Test
    fun `accepts app client after workspace SSO redirect`() {
        val targets = targets("workspace" to "https://app.slack.com/client/T123")
        assertEquals("workspace", slackPageTarget(targets, "acme.slack.com"))
    }

    @Test
    fun `waits for configured workspace while 2FA page is open`() {
        val targets = targets("2fa" to "https://slack.com/signin")
        assertNull(slackPageTarget(targets, "acme.slack.com"))
        assertEquals(listOf("slack.com"), devToolsPageHosts(targets))
    }

    @Test
    fun `recognizes only the loaded app root as workspace picker`() {
        assertTrue(isSlackWorkspacePicker(SlackPageState("complete", null, "https://app.slack.com/")))
        assertFalse(isSlackWorkspacePicker(SlackPageState("loading", null, "https://app.slack.com/")))
        assertFalse(isSlackWorkspacePicker(SlackPageState("complete", null, "https://app.slack.com/client/T1")))
        assertFalse(isSlackWorkspacePicker(SlackPageState("complete", null, "https://app.slack.com/signin")))
        assertFalse(isSlackWorkspacePicker(SlackPageState("complete", null, "https://slack.com/")))
        assertFalse(isSlackWorkspacePicker(SlackPageState("complete", null, null)))
    }

    @Test
    fun `selects token for configured workspace URL`() {
        val config = """{"teams":{"T1":{"url":"https://other.slack.com/","token":"xoxc-other"},"T2":{"url":"https://acme.slack.com/","token":"xoxc-acme"}}}"""
        assertEquals("xoxc-acme", slackToken(config, "acme.slack.com"))
        assertNull(slackToken(config, "missing.slack.com"))
    }

    @Test
    fun `selects token by workspace domain`() {
        val shortDomain = """{"teams":{"T1":{"domain":"other","token":"xoxc-other"},"T2":{"domain":"acme","token":"xoxc-acme"}}}"""
        val fullDomain = """{"teams":{"T1":{"domain":"acme.slack.com","token":"xoxc-acme"}}}"""
        assertEquals("xoxc-acme", slackToken(shortDomain, "acme.slack.com"))
        assertEquals("xoxc-acme", slackToken(fullDomain, "ACME.SLACK.COM"))
        assertNull(slackToken("""{"teams":{"T1":{"url":"https://acme.slack.com/","name":"acme"}}}""", "acme.slack.com"))
    }

    @Test
    fun `chrome profile is owner only on posix file systems`() {
        val temporaryDirectory = Files.createTempDirectory("slack-lean-mcp-profile-test")
        try {
            if (!Files.getFileStore(temporaryDirectory).supportsFileAttributeView(PosixFileAttributeView::class.java)) return
            val ownerOnly = setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            )
            val existing = Files.createDirectory(temporaryDirectory.resolve("existing"))
            Files.setPosixFilePermissions(
                existing,
                ownerOnly + setOf(
                    PosixFilePermission.GROUP_READ,
                    PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ,
                    PosixFilePermission.OTHERS_EXECUTE,
                ),
            )
            prepareChromeProfileDirectory(existing)
            assertEquals(ownerOnly, Files.getPosixFilePermissions(existing))

            val created = temporaryDirectory.resolve("created")
            prepareChromeProfileDirectory(created)
            assertTrue(Files.isDirectory(created))
            assertEquals(ownerOnly, Files.getPosixFilePermissions(created))
        } finally {
            temporaryDirectory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `workspace URL is normalized to host`() {
        assertEquals("acme.slack.com", slackWorkspaceHost("https://acme.slack.com/client/T1"))
        assertFailsWith<IllegalArgumentException> { slackWorkspaceHost(null) }
        assertFailsWith<IllegalArgumentException> { slackWorkspaceHost(" ") }
    }

    @Test
    fun `reads the browser process id from process info`() {
        val processInfo = buildJsonObject {
            put("processInfo", buildJsonArray {
                add(buildJsonObject { put("type", "renderer"); put("id", 42) })
                add(buildJsonObject { put("type", "browser"); put("id", 7) })
            })
        }
        assertEquals(7L, devToolsBrowserPid(processInfo))
        assertNull(devToolsBrowserPid(buildJsonObject { put("processInfo", buildJsonArray { }) }))
        assertNull(devToolsBrowserPid(buildJsonObject { }))
    }

    @Test
    fun `uses dedicated persistent profile by default`() {
        assertEquals(
            java.nio.file.Path.of("/home/test", ".slack-lean-mcp"),
            chromeProfileDirectory(emptyMap(), "/home/test"),
        )
    }

    @Test
    fun `chrome profile path can be overridden`() {
        assertEquals(
            java.nio.file.Path.of("/custom/slack-profile"),
            chromeProfileDirectory(mapOf("SLACK_CHROME_PROFILE" to "/custom/slack-profile"), "/home/test"),
        )
    }

    private fun targets(vararg pages: Pair<String, String>) = buildJsonObject {
        put("targetInfos", buildJsonArray {
            pages.forEach { (id, url) ->
                add(buildJsonObject {
                    put("targetId", id)
                    put("type", "page")
                    put("url", url)
                })
            }
        })
    }
}
