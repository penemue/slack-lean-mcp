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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlin.time.Duration
import kotlin.time.TimeSource

private const val MAX_FILTER_PAGES = 50

/**
 * Formats one line per item and applies a case-insensitive substring filter to those lines.
 * Without a filter, fetches a single page. Filtered searches follow cursors across at most
 * 50 pages, stop when the optional time budget runs out, and report when the scan is incomplete.
 * The filter argument and the filters list are merged: a line matches when it contains any keyword.
 * A line rejected by [keepLine] is skipped before the keyword match and before the limit apply, and when no
 * line is left, [emptyMessage] builds the nothing-found text from the keyword count.
 * Status and truncation messages are built from the item noun.
 * A Slack error during a multi-page scan keeps the matches collected so far and reports the failure.
 */
internal suspend fun renderPagedList(
    limit: Int,
    filter: String?,
    noun: String,
    filters: List<String> = emptyList(),
    itemsKey: String,
    format: (JsonObject) -> String,
    fetchPage: suspend (cursor: String?) -> JsonObject,
    scanBudget: Duration? = null,
    keepLine: (String) -> Boolean = { true },
    emptyMessage: ((Int) -> String)? = null,
): String {
    require(limit > 0) { "limit must be greater than zero" }
    val keywords = filterKeywords(filter, filters)
    val scansStarted = TimeSource.Monotonic.markNow()
    val lines = mutableListOf<String>()
    var cursor: String? = null
    var pageCount = 0
    var scannedCount = 0
    var hasMoreItems = false
    var pageLimitReached = false
    var budgetExhausted = false
    var pageFailure: SlackException? = null

    while (true) {
        val page = try {
            fetchPage(cursor)
        } catch (failure: SlackException) {
            if (lines.isEmpty()) throw failure
            pageFailure = failure
            break
        }
        pageCount++
        val items = page[itemsKey] as? JsonArray ?: JsonArray(emptyList())
        var itemIndex = 0
        while (itemIndex < items.size && lines.size < limit) {
            val item = items[itemIndex] as? JsonObject
            itemIndex++
            if (item == null) continue
            scannedCount++
            val line = format(item)
            if (keepLine(line) && (keywords.isEmpty() || keywords.any { line.contains(it, ignoreCase = true) })) {
                lines += line
            }
        }

        val nextCursor = page.nextCursor()
        hasMoreItems = nextCursor != null || itemIndex < items.size
        if (keywords.isEmpty() || lines.size >= limit || nextCursor == null) break
        if (pageCount >= MAX_FILTER_PAGES) {
            pageLimitReached = true
            break
        }
        if (scanBudget != null && scansStarted.elapsedNow() >= scanBudget) {
            budgetExhausted = true
            break
        }
        cursor = nextCursor
    }

    val body = when {
        lines.isNotEmpty() -> lines.joinToString("\n")
        else -> emptyMessage?.invoke(keywords.size) ?: defaultEmptyMessage(noun, keywords.size)
    }
    return buildString {
        append(body)
        if (keywords.isEmpty() && hasMoreItems) {
            append("\n… more $noun not shown; use filter to narrow the search")
        }
        if (pageLimitReached) {
            append("\nSearch is incomplete: scanned ")
            append(scannedCount)
            append(' ')
            append(noun)
            append(" across ")
            append(pageCount)
            append(" pages; more ")
            append(noun)
            append(" remain.")
        }
        if (budgetExhausted) {
            append("\nSearch stopped after ")
            append(pageCount)
            append(if (pageCount == 1) " page: the " else " pages: the ")
            append(scanBudget?.inWholeSeconds)
            append("s scan budget ran out; narrow the ")
            append(if (keywords.size > 1) "filters" else "filter")
            append(" to find the rest.")
        }
        pageFailure?.let { failure ->
            append("\nSearch stopped early after ")
            append(pageCount)
            append(if (pageCount == 1) " page: " else " pages: ")
            append(failure.message)
        }
    }
}

/**
 * Message shown when no line matched: singular for one keyword, plural for a filters batch.
 */
internal fun noMatchMessage(noun: String, keywordCount: Int): String =
    if (keywordCount > 1) "No $noun matched the filters." else "No $noun matched the filter."

/**
 * Builds the default nothing-found text: a plain miss without keywords, a filter miss with them.
 */
internal fun defaultEmptyMessage(noun: String, keywordCount: Int): String =
    if (keywordCount == 0) "No $noun found." else noMatchMessage(noun, keywordCount)

internal fun JsonObject.nextCursor(): String? =
    (this["response_metadata"] as? JsonObject)
        ?.string("next_cursor")
        ?.takeIf { it.isNotBlank() }

internal fun JsonObject.objects(key: String): List<JsonObject> =
    (this[key] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()

internal fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.boolean(key: String): Boolean =
    (this[key] as? JsonPrimitive)?.booleanOrNull == true
