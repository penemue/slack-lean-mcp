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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class DevToolsParsersTest {
    @Test
    fun `port file needs a port and a browser websocket path`() {
        assertEquals(9222 to "/devtools/browser/abc", devToolsPort(listOf("9222", "/devtools/browser/abc")))
        assertNull(devToolsPort(listOf("9222")))
        assertNull(devToolsPort(listOf("9222", "devtools/browser/abc")))
        assertNull(devToolsPort(listOf("not-a-port", "/devtools/browser/abc")))
    }

    @Test
    fun `cookies without a name, value or domain are skipped`() {
        val result = buildJsonObject {
            put(
                "cookies",
                buildJsonArray {
                    add(buildJsonObject { put("name", "d"); put("value", "xyz"); put("domain", ".slack.com") })
                    add(buildJsonObject { put("name", "incomplete"); put("value", "y") })
                    add(buildJsonObject { put("name", "z"); put("value", "w"); put("domain", ".slack.com") })
                },
            )
        }
        assertEquals(
            listOf(ChromeCookie("d", "xyz", ".slack.com"), ChromeCookie("z", "w", ".slack.com")),
            devToolsCookies(result),
        )
        assertEquals(emptyList(), devToolsCookies(buildJsonObject { }))
    }

    @Test
    fun `page is shown only when a page target exists`() {
        val withPage = buildJsonObject {
            put("targetInfos", buildJsonArray { add(buildJsonObject { put("type", "page") }) })
        }
        val workerOnly = buildJsonObject {
            put("targetInfos", buildJsonArray { add(buildJsonObject { put("type", "service_worker") }) })
        }
        assertTrue(devToolsShowsPage(withPage))
        assertFalse(devToolsShowsPage(workerOnly))
        assertFalse(devToolsShowsPage(buildJsonObject { }))
    }
}
