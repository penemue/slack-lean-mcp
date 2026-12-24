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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.time.Instant

private const val MAX_MESSAGE_TEXT = 2000
private const val MAX_SEARCH_MATCH_TEXT = 400
private const val MAX_LISTED_FILES = 3

internal enum class MessageDetail {
    COMPACT,
    FULL,
}

/**
 * Returns full responses unchanged and applies a compact renderer to compact responses.
 */
internal fun renderMessageResponse(
    detail: MessageDetail,
    raw: String,
    render: (JsonObject) -> String,
): String = if (detail == MessageDetail.FULL) {
    raw
} else {
    render(Json.parseToJsonElement(raw) as JsonObject)
}

/**
 * Parses the requested message detail, treating an absent or blank value as compact.
 */
internal fun messageDetail(value: String?): MessageDetail = when (value?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }) {
    null, "compact" -> MessageDetail.COMPACT
    "full" -> MessageDetail.FULL
    else -> throw IllegalArgumentException("detail must be 'compact' or 'full'")
}

/**
 * Formats channel messages as single lines with timestamps, authors, text, and compact markers.
 * An author legend follows the lines when at least one author ID resolves through [userLabel].
 */
internal fun renderConversationHistory(page: JsonObject, userLabel: (String) -> String? = { null }): String {
    val messages = page.objects("messages")
    val body = messages.joinToString("\n") { formatMessage(it, includeThread = true) }
        .ifEmpty { "No messages found." }
    return withPagination(withAuthorLegend(body, messages, userLabel), page)
}

/**
 * Renders a history response only when its sole message has the requested timestamp.
 * Both detail modes report a missing exact match instead of returning another message.
 */
internal fun renderExactHistoryMessage(
    detail: MessageDetail,
    raw: String,
    channelId: String,
    messageTs: String,
    userLabel: (String) -> String? = { null },
): String {
    val page = Json.parseToJsonElement(raw) as JsonObject
    val messages = page.objects("messages")
    if (messages.size != 1 || messages.single().string("ts") != messageTs) {
        return "Message $messageTs was not found in channel $channelId."
    }
    return if (detail == MessageDetail.FULL) raw else renderConversationHistory(page, userLabel)
}

/**
 * Marks the message with the requested root timestamp as ROOT and renders the other messages as replies.
 * Falls back to the first message when the root timestamp is absent. An author legend follows the lines
 * when at least one author ID resolves through [userLabel].
 */
internal fun renderConversationReplies(
    page: JsonObject,
    rootTs: String? = null,
    userLabel: (String) -> String? = { null },
): String {
    val messages = page.objects("messages")
    if (messages.isEmpty()) return withPagination("No messages found.", page)

    val root = rootTs ?: messages.first().string("ts")
    var rootRendered = false
    val lines = mutableListOf<String>()
    val rendered = mutableListOf<JsonObject>()
    messages.forEach { message ->
        val isRoot = message.string("ts") == root
        if (isRoot) {
            if (rootRendered) return@forEach
            rootRendered = true
        }
        val prefix = if (isRoot) "ROOT  " else "  ↳   "
        lines += formatMessage(message, prefix = prefix)
        rendered += message
    }
    return withPagination(withAuthorLegend(lines.joinToString("\n"), rendered, userLabel), page)
}

/**
 * Formats search matches with channel IDs, names, and the search paging position. Permalinks are not printed;
 * they are built from the channel ID, the message ts, and the workspace host (see the search tool description).
 * An author legend follows the matches when at least one author ID resolves through [userLabel].
 */
internal fun renderMessageSearch(page: JsonObject, userLabel: (String) -> String? = { null }): String {
    val result = page["messages"] as? JsonObject
    val matches = result?.objects("matches").orEmpty()
    val paging = result?.get("paging") as? JsonObject
    val total = result?.int("total") ?: paging?.int("total") ?: matches.size
    val pageNumber = paging?.int("page") ?: 1
    val pages = paging?.int("pages") ?: pageNumber

    val lines = mutableListOf("Total: $total; page $pageNumber of $pages")
    if (matches.isEmpty()) {
        lines += "No results found."
    } else {
        lines += searchSummary(matches)
        matches.mapTo(lines) { match ->
            val channel = searchChannelLabel(match)
            buildString {
                append(channel)
                append("  ")
                append(formatMessage(match, textLimit = MAX_SEARCH_MATCH_TEXT))
            }
        }
        authorLegend(matches, userLabel)?.let { lines += it }
    }
    if (pageNumber < pages) lines += "More results available; pass page=${pageNumber + 1}"
    return lines.joinToString("\n")
}

private fun searchChannelId(match: JsonObject): String =
    (match["channel"] as? JsonObject)?.string("id")
        ?: match.string("channel")
        ?: "-"

/**
 * Channel ID followed by the channel name when Slack returns it, e.g. `C012AB3CD #general`.
 */
private fun searchChannelLabel(match: JsonObject): String {
    val id = searchChannelId(match)
    val name = (match["channel"] as? JsonObject)?.string("name")?.takeIf { it.isNotBlank() }
    return if (name != null) "$id  #$name" else id
}

/**
 * One line describing the matches on the current page: their count, channels with counts, and the date range.
 */
private fun searchSummary(matches: List<JsonObject>): String {
    val channels = matches.groupingBy { searchChannelId(it) }.eachCount()
        .entries.sortedByDescending { it.value }
        .joinToString(", ") { "${it.key} (${it.value})" }
    val dates = matches.mapNotNull { messageTimestamp(it.string("ts"))?.substringBefore('T') }.sorted()
    val range = when {
        dates.isEmpty() -> "unknown"
        dates.first() == dates.last() -> dates.first()
        else -> "${dates.first()}..${dates.last()}"
    }
    return "Summary: ${matches.size} on this page; channels $channels; dates $range"
}

private fun withPagination(body: String, page: JsonObject): String {
    val cursor = page.nextCursor()
    return when {
        cursor != null -> "$body\nMore messages available; pass cursor=$cursor"
        page.boolean("has_more") -> "$body\nMore messages available, but Slack returned no cursor."
        else -> body
    }
}

private fun withAuthorLegend(body: String, messages: List<JsonObject>, userLabel: (String) -> String?): String =
    authorLegend(messages, userLabel)?.let { "$body\n$it" } ?: body

/**
 * Builds one legend line that maps the author IDs of the rendered messages to their directory labels,
 * in first-appearance order. Returns null when no ID resolves through [userLabel].
 */
internal fun authorLegend(messages: List<JsonObject>, userLabel: (String) -> String?): String? {
    val entries = messages
        .mapNotNull { message -> message.string("user")?.takeIf { it.isNotBlank() } }
        .distinct()
        .mapNotNull { id -> userLabel(id)?.let { label -> "$id = $label" } }
    return if (entries.isEmpty()) null else "Authors: " + entries.joinToString("; ")
}

private fun formatMessage(
    message: JsonObject,
    prefix: String = "",
    includeThread: Boolean = false,
    textLimit: Int = MAX_MESSAGE_TEXT,
): String = buildString {
    append(prefix)
    append(message.string("ts") ?: "-")
    append("  ")
    append(messageAuthor(message))
    messageTimestamp(message.string("ts"))?.let {
        append("  ")
        append(it)
    }
    val text = messageText(message, textLimit)
    if (text.isNotEmpty()) {
        append("  ")
        append(text)
    }
    if (message["edited"] != null && message["edited"] !is JsonNull) append(" [edited]")
    if (message.string("bot_id") != null || message["bot_profile"] is JsonObject ||
        message.string("subtype") == "bot_message"
    ) {
        append(" [bot]")
    }
    message.string("subtype")?.takeIf { it.isNotBlank() }?.let { append(" [subtype: $it]") }
    messageReactions(message)?.let {
        append(" [")
        append(it)
        append(']')
    }
    if (includeThread) {
        val replies = message.int("reply_count") ?: 0
        if (replies > 0) append(" [thread: $replies replies]")
    }
    appendFiles(message)
}

private fun messageAuthor(message: JsonObject): String =
    message.string("user")?.takeIf { it.isNotBlank() }
        ?: message.string("username")?.takeIf { it.isNotBlank() }
        ?: (message["bot_profile"] as? JsonObject)?.string("name")?.takeIf { it.isNotBlank() }
        ?: "-"

private fun messageTimestamp(ts: String?): String? =
    ts?.substringBefore('.')?.toLongOrNull()?.let { Instant.ofEpochSecond(it).toString() }

private fun messageText(message: JsonObject, textLimit: Int): String {
    val primary = message.string("text")?.takeIf { it.isNotBlank() }
    if (primary != null) return normalizeText(primary).truncated(textLimit)

    val parts = mutableListOf<String>()
    val blocks = message["blocks"] as? JsonArray
    val attachments = message["attachments"] as? JsonArray
    if (blocks != null) extractBlocks(blocks, parts)
    if (attachments != null) extractAttachments(attachments, parts)
    if (parts.isNotEmpty()) return normalizeText(parts.joinToString(" | ")).truncated(textLimit)

    val hasStructuredContent = !blocks.isNullOrEmpty() || !attachments.isNullOrEmpty()
    return if (hasStructuredContent) "[non-text content; use detail=full]" else ""
}

private fun normalizeText(text: String): String = text.trim()
    .replace("\r\n", "\n")
    .replace('\r', '\n')
    .replace("\n", "\\n")

private fun String.truncated(limit: Int): String =
    if (length > limit) take(limit) + "… [truncated]" else this

private fun extractBlocks(blocks: JsonArray, parts: MutableList<String>) {
    for (element in blocks) {
        val block = element as? JsonObject ?: continue
        when (block.string("type")) {
            "section" -> {
                addText(block["text"], parts)
                (block["fields"] as? JsonArray)?.forEach { addText(it, parts) }
            }
            "header" -> addText(block["text"], parts)
            "context" -> (block["elements"] as? JsonArray)?.forEach { addText(it, parts) }
            "rich_text" -> addRichText(block, parts)
            "image" -> addPart(parts, block.string("alt_text"))
            else -> addText(block["text"], parts)
        }
    }
}

private fun addText(element: JsonElement?, parts: MutableList<String>) {
    when (element) {
        is JsonPrimitive -> addPart(parts, element.content)
        is JsonObject -> {
            addPart(parts, element.string("text"))
            if (element.string("text") == null) addPart(parts, element.string("alt_text"))
        }
        is JsonArray -> element.forEach { addText(it, parts) }
        else -> Unit
    }
}

private fun addRichText(element: JsonElement, parts: MutableList<String>) {
    when (element) {
        is JsonArray -> element.forEach { addRichText(it, parts) }
        is JsonObject -> {
            addPart(parts, element.string("text"))
            if (element.string("type") == "emoji") {
                element.string("name")?.let { addPart(parts, ":$it:") }
            }
            element["elements"]?.let { addRichText(it, parts) }
        }
        else -> Unit
    }
}

private fun extractAttachments(attachments: JsonArray, parts: MutableList<String>) {
    for (element in attachments) {
        val attachment = element as? JsonObject ?: continue
        addPart(parts, attachment.string("pretext"))
        addPart(parts, attachment.string("title"))
        val text = attachment.string("text")?.takeIf { it.isNotBlank() }
        addPart(parts, text ?: attachment.string("fallback"))
        (attachment["fields"] as? JsonArray)?.forEach { fieldElement ->
            val field = fieldElement as? JsonObject ?: return@forEach
            val fieldText = listOfNotNull(field.string("title"), field.string("value"))
                .filter { it.isNotBlank() }
                .joinToString(": ")
            addPart(parts, fieldText)
        }
    }
}

private fun addPart(parts: MutableList<String>, value: String?) {
    val clean = value?.trim()?.takeIf { it.isNotEmpty() } ?: return
    if (clean !in parts) parts += clean
}

private fun messageReactions(message: JsonObject): String? =
    (message["reactions"] as? JsonArray)
        ?.mapNotNull { reactionElement ->
            val reaction = reactionElement as? JsonObject ?: return@mapNotNull null
            val name = reaction.string("name") ?: return@mapNotNull null
            val count = reaction.int("count") ?: 0
            "$name×$count"
        }
        ?.takeIf { it.isNotEmpty() }
        ?.joinToString(", ")

private fun StringBuilder.appendFiles(message: JsonObject) {
    val files = message.objects("files")
    if (files.isEmpty()) return
    val descriptions = files.take(MAX_LISTED_FILES).map { file ->
        val name = file.string("name") ?: file.string("title") ?: "file"
        val type = file.string("filetype") ?: file.string("mimetype")
        if (type == null) name else "$name ($type)"
    }
    val remaining = files.size - MAX_LISTED_FILES
    append(descriptions.joinToString(", ", prefix = " [files: "))
    if (remaining > 0) append(" +$remaining more")
    append(']')
}

private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
