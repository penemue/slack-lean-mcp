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

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Message shown when Slack reports no members for the requested channel.
 */
internal const val NO_MEMBERS_MESSAGE = "No members found."

/**
 * Formats one compact line per channel member: the user ID followed, when the cached user directory knows the
 * user, by the display label from [userLabel]. Lines past [limit] are dropped and reported as a remainder, and
 * the Slack next cursor is printed last so the following page can be read with cursor=.
 */
internal fun renderChannelMembers(
    page: JsonObject,
    limit: Int,
    userLabel: (String) -> String? = { null },
): String {
    val members = (page["members"] as? JsonArray)
        ?.filterIsInstance<JsonPrimitive>()
        ?.map { it.content }
        ?.filter { it.isNotBlank() }
        .orEmpty()
    val shown = members.take(limit)
    return buildString {
        if (shown.isEmpty()) {
            append(NO_MEMBERS_MESSAGE)
        } else {
            append(shown.joinToString("\n") { id -> formatChannelMember(id, userLabel) })
            val hidden = members.size - shown.size
            if (hidden > 0) {
                append("\n… ")
                append(hidden)
                append(" more members not shown; raise limit to see them")
            }
        }
        page.nextCursor()?.let { cursor ->
            append("\nMore members available; pass cursor=")
            append(cursor)
        }
    }
}

/**
 * Formats one member as the user ID and the label resolved through [userLabel], falling back to the plain ID.
 */
internal fun formatChannelMember(userId: String, userLabel: (String) -> String? = { null }): String =
    userLabel(userId)?.let { label -> "$userId  $label" } ?: userId
