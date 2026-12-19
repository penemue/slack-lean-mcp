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

import java.net.URI
import java.nio.file.Path
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

internal const val DIAGNOSTIC_INTERVAL_NANOS = 5_000_000_000L

internal data class SlackPageState(val ready: String?, val config: String?, val url: String?)

/**
 * Matches Slack's signed-in app landing page, where workspace launch links are available.
 */
internal fun isSlackWorkspacePicker(state: SlackPageState): Boolean {
    if (state.ready != "complete") return false
    val uri = state.url?.let { url -> runCatching { URI(url) }.getOrNull() } ?: return false
    return uri.host.equals("app.slack.com", ignoreCase = true) && (uri.path.isNullOrEmpty() || uri.path == "/")
}

/**
 * Finds the configured workspace page, falling back to Slack's app page instead of an unrelated browser or 2FA page.
 */
internal fun slackPageTarget(result: JsonObject, workspaceHost: String): String? {
    val pages = (result["targetInfos"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        .filter { it.stringValue("type") == "page" }
    val selected = pages.firstOrNull { pageHost(it) == workspaceHost }
        ?: pages.firstOrNull { pageHost(it) == "app.slack.com" }
    return selected?.stringValue("targetId")
}

internal fun devToolsPageHosts(result: JsonObject): List<String> =
    (result["targetInfos"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        .filter { it.stringValue("type") == "page" }
        .mapNotNull(::pageHost)

private fun pageHost(target: JsonObject): String? =
    target.stringValue("url")?.let { url -> runCatching { URI(url).host }.getOrNull() }

internal fun chromeProfileDirectory(
    variables: Map<String, String> = System.getenv(),
    userHome: String = System.getProperty("user.home"),
): Path = variables["SLACK_CHROME_PROFILE"]?.takeIf { it.isNotBlank() }?.let(Path::of)
    ?: Path.of(userHome, ".slack-lean-mcp")
