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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlin.time.Duration

/**
 * Formats one line per channel: id, #name, optional topic, optional member count, and the
 * private, shared and member markers. A direct message prints its peer instead of a name, resolved
 * through [userLabel] and falling back to the peer ID; a group message prints its own name.
 */
internal suspend fun renderChannelsList(
    limit: Int,
    filter: String?,
    scanBudget: Duration? = null,
    filters: List<String> = emptyList(),
    userLabel: (String) -> String? = { null },
    fetchPage: suspend (cursor: String?) -> JsonObject,
): String = renderPagedList(
    limit = limit,
    filter = filter,
    noun = "channels",
    filters = filters,
    itemsKey = "channels",
    format = { channel -> formatChannel(channel, userLabel) },
    fetchPage = fetchPage,
    scanBudget = scanBudget,
)

/**
 * Formats a channel object, treating one without a name as a direct message.
 * [userLabel] resolves a user ID to its display label and is called for direct messages only.
 */
internal fun formatChannel(channel: JsonObject, userLabel: (String) -> String? = { null }): String {
    val id = channel.string("id").orEmpty()
    if (isDirectMessage(channel)) return formatDirectMessage(id, channel, userLabel)
    val topic = (channel["topic"] as? JsonObject)?.string("value")?.takeIf { it.isNotBlank() }
    val members = (channel["num_members"] as? JsonPrimitive)?.intOrNull
    return buildString {
        append(id)
        append("  ")
        if (!channel.boolean("is_mpim")) append('#')
        append(channel.string("name").orEmpty())
        if (topic != null) {
            append(" — ")
            append(topic)
        }
        if (members != null) {
            append(" (")
            append(members)
            append(" members)")
        }
        if (channel.boolean("is_private")) append(" [private]")
        if (channel.boolean("is_shared") || channel.boolean("is_ext_shared")) append(" [shared]")
        if (channel.boolean("is_member")) append(" [member]")
    }
}

private fun isDirectMessage(channel: JsonObject): Boolean =
    channel.boolean("is_im") ||
        (channel.string("name").isNullOrBlank() && !channel.string("user").isNullOrBlank())

private fun formatDirectMessage(id: String, channel: JsonObject, userLabel: (String) -> String?): String =
    buildString {
        append(id)
        channel.string("user")?.takeIf { it.isNotBlank() }?.let { peer ->
            append("  ")
            append(userLabel(peer) ?: peer)
        }
        if (channel.boolean("is_member")) append(" [member]")
    }
