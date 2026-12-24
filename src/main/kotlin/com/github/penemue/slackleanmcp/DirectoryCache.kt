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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal val DIRECTORY_REFRESH_INTERVAL = 30.minutes
internal val DIRECTORY_RETRY_DELAY = 2.minutes

internal const val DIRECTORY_REFRESH_ENV = "SLACK_DIRECTORY_REFRESH_MINUTES"

/**
 * Reads the directory refresh period in minutes from the environment, falling back to the default when unset.
 */
internal fun directoryRefreshInterval(value: String?, default: Duration = DIRECTORY_REFRESH_INTERVAL): Duration {
    val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return default
    val minutes = raw.toLongOrNull()
    require(minutes != null && minutes > 0) {
        "$DIRECTORY_REFRESH_ENV must be a positive number of minutes"
    }
    return minutes.minutes
}

private val DIRECTORY_PAGE_PAUSE = 1.seconds

/**
 * Long-lived snapshot of the workspace directory (channels or users) built in the background.
 * Filtered searches then run locally without Slack requests; until the first snapshot arrives the caller
 * falls back to a live scan.
 */
internal class DirectoryCache(
    private val itemsKey: String,
    private val fetchPage: suspend (cursor: String?) -> JsonObject,
    private val format: (JsonObject) -> String,
    private val entryOf: (JsonObject) -> Pair<String, String>? = { null },
    private val pagePause: Duration = DIRECTORY_PAGE_PAUSE,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    internal data class Snapshot(
        val lines: List<String>,
        val builtAtMillis: Long,
        val entries: Map<String, String> = emptyMap(),
    )

    @Volatile
    private var current: Snapshot? = null
    private val refreshMutex = Mutex()

    fun snapshot(): Snapshot? = current

    /**
     * Looks up an entry of the last published snapshot by its key.
     */
    fun entry(key: String): String? = current?.entries?.get(key)

    /**
     * Reads every page with a pause between requests and replaces the snapshot only after the last page arrives,
     * so a rate limit or network failure keeps the previous snapshot.
     */
    suspend fun refresh() {
        refreshMutex.withLock {
            val lines = mutableListOf<String>()
            val entries = mutableMapOf<String, String>()
            var cursor: String? = null
            while (true) {
                val page = fetchPage(cursor)
                for (item in page.objects(itemsKey)) {
                    lines += format(item)
                    entryOf(item)?.let { (key, value) -> entries[key] = value }
                }
                cursor = page.nextCursor() ?: break
                delay(pagePause)
            }
            current = Snapshot(lines, nowMillis(), entries)
        }
    }
}

/**
 * Merges snapshots taken from several caches into one list, keeping the snapshot order and reporting the oldest
 * build time so the age printed to the caller never understates how old the data is.
 */
internal fun mergeSnapshots(snapshots: List<DirectoryCache.Snapshot>): DirectoryCache.Snapshot {
    require(snapshots.isNotEmpty()) { "at least one snapshot is required" }
    val single = snapshots.singleOrNull()
    if (single != null) return single
    return DirectoryCache.Snapshot(
        lines = snapshots.flatMap { it.lines },
        builtAtMillis = snapshots.minOf { it.builtAtMillis },
    )
}

/**
 * Builds the directory caches at once and then refreshes them on the interval, retrying sooner after a failure.
 * A failed refresh is logged and leaves the previous snapshot in place. A tick without a cached Slack session
 * is skipped and waits for the regular interval instead of the retry delay.
 */
internal fun CoroutineScope.refreshDirectories(
    caches: List<DirectoryCache>,
    log: (String) -> Unit,
    refreshInterval: Duration = DIRECTORY_REFRESH_INTERVAL,
    retryDelay: Duration = DIRECTORY_RETRY_DELAY,
): Job = launch(Dispatchers.IO) {
    while (isActive) {
        var failed = false
        for (cache in caches) {
            try {
                cache.refresh()
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: SlackCredentialsUnavailable) {
                log("directory cache refresh skipped: no cached Slack session")
                break
            } catch (failure: Exception) {
                failed = true
                log("directory cache refresh failed: ${failure.message ?: failure}")
            }
        }
        delay(if (failed) retryDelay else refreshInterval)
    }
}

/**
 * Filters a cached directory snapshot locally and caps the result at limit lines.
 * The filter argument and the filters list are merged: a line is kept once when it contains any keyword.
 * A line rejected by [keepLine] is skipped before the keyword match and before the limit apply, and when no
 * line is left, [emptyMessage] builds the nothing-found text from the keyword count.
 * A [cursor] printed by an earlier call continues the matched list from its offset; a cursor of another list,
 * of a changed cache or of another filter is rejected.
 * The trailing note tells the caller how old the snapshot is.
 */
internal fun renderCachedList(
    lines: List<String>,
    limit: Int,
    filter: String?,
    noun: String,
    snapshotAge: Duration,
    filters: List<String> = emptyList(),
    keepLine: (String) -> Boolean = { true },
    emptyMessage: ((Int) -> String)? = null,
    cursor: String? = null,
): String {
    require(limit > 0) { "limit must be greater than zero" }
    val keywords = filterKeywords(filter, filters)
    val candidates = lines.filter(keepLine)
    val matched = if (keywords.isEmpty()) {
        candidates
    } else {
        candidates.filter { line -> keywords.any { line.contains(it, ignoreCase = true) } }
    }
    if (matched.isEmpty()) {
        return emptyMessage?.invoke(keywords.size) ?: defaultEmptyMessage(noun, keywords.size)
    }
    val fingerprint = cachedListFingerprint(matched)
    val offset = cursor?.let { cursorOffset(it, fingerprint) } ?: 0
    if (offset >= matched.size) {
        return "No more $noun beyond this cursor.\n${cacheAgeNote(noun, snapshotAge)}"
    }
    val page = matched.subList(offset, minOf(offset + limit, matched.size))
    val remaining = matched.size - offset - page.size
    return buildString {
        append(page.joinToString("\n"))
        if (remaining > 0) {
            append("\n… ")
            append(remaining)
            append(" more ")
            append(noun)
            append(" matched; pass cursor=")
            append(cachedListCursor(offset + page.size, fingerprint))
            append(" for the next page, or narrow the ")
            append(if (keywords.size > 1) "filters" else "filter")
            append(" or raise limit")
        }
        append('\n')
        append(cacheAgeNote(noun, snapshotAge))
    }
}

/**
 * Cursor version of a cached list page; a value of any other shape is rejected by [renderCachedList].
 */
internal const val LIST_CURSOR_VERSION = "v1"

/**
 * Builds the cursor that continues a cached list from the given offset.
 */
internal fun cachedListCursor(offset: Int, fingerprint: String): String =
    "$LIST_CURSOR_VERSION:$offset:$fingerprint"

/**
 * Fingerprints the matched lines, so the cursor stops working when the cache or the filter changes the list.
 */
internal fun cachedListFingerprint(matched: List<String>): String =
    matched.hashCode().toUInt().toString(16).padStart(8, '0')

/**
 * Rejects a cached list cursor when the request has to be served by a live Slack scan.
 */
internal fun rejectLiveScanCursor(cursor: String?, noun: String) {
    require(cursor == null) { "cursor is printed only for the cached $noun list; repeat the call without cursor" }
}

private val LIST_CURSOR_PATTERN = Regex("^$LIST_CURSOR_VERSION:(\\d{1,9}):([0-9a-f]{8})$")

private fun cursorOffset(cursor: String, fingerprint: String): Int {
    val match = requireNotNull(LIST_CURSOR_PATTERN.matchEntire(cursor)) {
        "cursor is not a valid list cursor; pass back a cursor printed by a previous call"
    }
    require(match.groupValues[2] == fingerprint) {
        "cursor no longer matches the cached list; call the tool again without cursor"
    }
    return match.groupValues[1].toInt()
}

private fun cacheAgeNote(noun: String, snapshotAge: Duration): String =
    "Cached $noun refreshed ${snapshotAge.inWholeMinutes} minutes ago"
