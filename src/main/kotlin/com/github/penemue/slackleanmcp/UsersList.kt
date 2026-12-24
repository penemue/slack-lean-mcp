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

import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration

/**
 * Formats one line per user: id, real name, username, optional title, and bot/deleted markers.
 */
internal suspend fun renderUsersList(
    limit: Int,
    filter: String?,
    scanBudget: Duration? = null,
    filters: List<String> = emptyList(),
    fetchPage: suspend (cursor: String?) -> JsonObject,
): String = renderPagedList(
    limit = limit,
    filter = filter,
    noun = "users",
    filters = filters,
    itemsKey = "members",
    format = ::formatUser,
    fetchPage = fetchPage,
    scanBudget = scanBudget,
)

internal fun formatUser(user: JsonObject): String {
    val profile = user["profile"] as? JsonObject
    val name = user.string("name").orEmpty()
    val realName = user.string("real_name")?.takeIf { it.isNotBlank() }
        ?: profile?.string("real_name")?.takeIf { it.isNotBlank() }
        ?: name
    val title = profile?.string("title")?.takeIf { it.isNotBlank() }
    return buildString {
        append(user.string("id").orEmpty())
        append("  ")
        append(realName)
        if (name.isNotEmpty()) {
            append(" (@")
            append(name)
            append(')')
        }
        if (title != null) {
            append(" — ")
            append(title)
        }
        if (user.boolean("is_bot") || user.boolean("is_app_user")) append(" [bot]")
        if (user.boolean("deleted")) append(" [deleted]")
    }
}

/**
 * Formats a user for one-line references: @username (Real Name), or @username when the real name
 * is absent or matches the username. Returns null when the user has neither.
 */
internal fun userDirectoryLabel(user: JsonObject): String? {
    val profile = user["profile"] as? JsonObject
    val name = user.string("name")?.takeIf { it.isNotBlank() }
    val realName = user.string("real_name")?.takeIf { it.isNotBlank() }
        ?: profile?.string("real_name")?.takeIf { it.isNotBlank() }
    return when {
        name != null && realName != null && realName != name -> "@$name ($realName)"
        name != null -> "@$name"
        else -> realName
    }
}

/**
 * Builds the directory cache entry of a user: its ID and the label from [userDirectoryLabel].
 * Returns null when either is absent.
 */
internal fun userLabelEntry(user: JsonObject): Pair<String, String>? {
    val id = user.string("id")?.takeIf { it.isNotBlank() } ?: return null
    val label = userDirectoryLabel(user) ?: return null
    return id to label
}
