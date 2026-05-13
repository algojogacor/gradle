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


/**
 * Persistence for [IndexedVariant] lists. Binary file format:
 *   magic: 4 bytes ("CCSI" = Configuration Cache Superset Index)
 *   formatVersion: int
 *   count: int
 *   for each variant:
 *     fullKey: UTF
 *     requestedTasks: int count + UTF entries
 *     taskGraphAccessed: boolean
 *
 * Reads from a missing file or one with an unknown format version return an
 * empty list rather than throwing — callers fall back to "no index, cold store".
 */
internal
class SupersetIndexFile(private val file: java.io.File) {

    fun read(): List<IndexedVariant> {
        if (!file.isFile) return emptyList()
        try {
            java.io.DataInputStream(file.inputStream().buffered()).use { input ->
                val magic = ByteArray(MAGIC.size).also { input.readFully(it) }
                if (!magic.contentEquals(MAGIC)) return emptyList()
                val version = input.readInt()
                if (version != FORMAT_VERSION) return emptyList()
                val count = input.readInt()
                return (0 until count).map {
                    val fullKey = input.readUTF()
                    val taskCount = input.readInt()
                    val tasks = (0 until taskCount).map { input.readUTF() }
                    val accessed = input.readBoolean()
                    IndexedVariant(fullKey, tasks, accessed)
                }
            }
        } catch (_: java.io.IOException) {
            // Covers EOFException (subclass) too — partial/corrupt files fall back to empty.
            return emptyList()
        }
    }

    fun write(variants: List<IndexedVariant>) {
        file.parentFile?.let { java.nio.file.Files.createDirectories(it.toPath()) }
        java.io.DataOutputStream(file.outputStream().buffered()).use { out ->
            out.write(MAGIC)
            out.writeInt(FORMAT_VERSION)
            out.writeInt(variants.size)
            for (v in variants) {
                out.writeUTF(v.fullKey)
                out.writeInt(v.requestedTasks.size)
                v.requestedTasks.forEach(out::writeUTF)
                out.writeBoolean(v.taskGraphAccessed)
            }
        }
    }

    companion object {
        private val MAGIC = byteArrayOf('C'.code.toByte(), 'C'.code.toByte(), 'S'.code.toByte(), 'I'.code.toByte())
        private const val FORMAT_VERSION = 1
    }
}
