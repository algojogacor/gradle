/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.gradle.internal.cc.impl


internal
data class IndexedVariant(
    val fullKey: String,
    val requestedTasks: List<String>,
    val taskGraphAccessed: Boolean
)


internal
data class CompatibleEntry(
    val fullKey: String,
    val storedRequestedTasks: List<String>
)


/**
 * Pure selection logic for the superset index. No I/O — see `SupersetIndexFile`
 * (added in a later task) for persistence.
 */
internal
object SupersetIndex {

    /**
     * Picks the best variant for [requested], or null if no compatible variant exists.
     *
     * Rules (spec §4):
     *  1. Exact match wins (always allowed, even when taskGraphAccessed).
     *  2. Otherwise smallest strict superset (variants with taskGraphAccessed are excluded).
     *  3. Tie-break for smallest-superset is the caller's responsibility (LRU via
     *     fileAccessTimeJournal); this function returns the first variant of the smallest size.
     */
    fun selectBestMatch(variants: List<IndexedVariant>, requested: List<String>): IndexedVariant? {
        val requestedSet = requested.toSet()

        // Step 1: exact match.
        variants.firstOrNull { it.requestedTasks.toSet() == requestedSet }
            ?.let { return it }

        // Step 2: strict supersets, excluding flagged variants.
        val eligibleSupersets = variants.filter { v ->
            !v.taskGraphAccessed && requestedSet.size < v.requestedTasks.toSet().size && requestedSet.all { it in v.requestedTasks }
        }
        if (eligibleSupersets.isEmpty()) return null

        return eligibleSupersets.minByOrNull { it.requestedTasks.size }
    }
}
