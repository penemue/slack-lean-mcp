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

import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Remembers when Slack's rate limit for a method expires, so repeat calls fail fast without an HTTP request.
 * Slack limits are tracked per method, so one blocked method does not silence the others.
 */
internal class RateLimitGate(private val nowMillis: () -> Long = System::currentTimeMillis) {
    private val blockedUntil = ConcurrentHashMap<String, Long>()

    /**
     * Blocks a method for at least the given wait, keeping the later deadline when calls overlap.
     */
    fun block(method: String, wait: Duration) {
        val deadline = nowMillis() + wait.inWholeMilliseconds
        blockedUntil.merge(method, deadline) { current, candidate -> maxOf(current, candidate) }
    }

    /**
     * Returns how long a method stays blocked and drops an expired deadline.
     */
    fun remaining(method: String): Duration {
        val deadline = blockedUntil[method] ?: return Duration.ZERO
        val left = deadline - nowMillis()
        if (left <= 0) {
            blockedUntil.remove(method, deadline)
            return Duration.ZERO
        }
        return left.milliseconds
    }

    fun clear(method: String) {
        blockedUntil.remove(method)
    }
}

/**
 * Rounds a rate-limit wait up to whole seconds so a message never promises an earlier retry than Slack allows.
 */
internal fun rateLimitWaitSeconds(wait: Duration): Long = (wait.inWholeMilliseconds + 999) / 1000
