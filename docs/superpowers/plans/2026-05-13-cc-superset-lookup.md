# Configuration Cache Superset Lookup — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Reuse Configuration Cache entries when the current request's task list is a subset of a previously stored entry's task list, with correctness gates for builds that observe the task graph during configuration.

**Architecture:** Add an environment-scoped index alongside existing entry dirs. Each environment-key gets a file listing variants `(fullKey, requestedTasks, taskGraphAccessed)`. At lookup, find smallest superset; at store, record the variant. Synthesize `-x`-style filters on the loaded work graph to drop tasks not in the current request. A new `TaskExecutionGraphInternal` wrapper tracks user-code graph access during store to flag entries as superset-ineligible.

**Tech Stack:** Kotlin, JUnit 4, Groovy/Spock for integ tests, Gradle binary stream format.

**Reference spec:** `docs/superpowers/specs/2026-05-13-cc-superset-lookup-design.md`

**Worktree:** The user gates worktree creation on confirmation (CLAUDE.md). Confirm with the user before invoking `superpowers:using-git-worktrees`. Suggested branch name: ask the user (per CLAUDE.md: "Before creating any git branch... always stop and ask me what I'd like to name it").

---

## File Structure

**New files:**
- `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheEnvironmentKey.kt` — environment-scoped key (everything except `requestedTaskNames`).
- `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/SupersetIndex.kt` — `IndexedVariant`, `CompatibleEntry`, `SupersetIndexFile` reader/writer.
- `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/fingerprint/TaskGraphAccessTrackingTaskExecutionGraph.kt` — wrapper that pings the fingerprint controller on user-code graph access.
- `platforms/core-configuration/configuration-cache/src/test/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheEnvironmentKeyTest.kt` — unit tests.
- `platforms/core-configuration/configuration-cache/src/test/kotlin/org/gradle/internal/cc/impl/SupersetIndexTest.kt` — unit tests for index serialization + variant selection.

**Modified files:**
- `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheRepository.kt` — `findCompatibleEntry`, `recordEntry`, cleanup exclusion.
- `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/DefaultConfigurationCache.kt` — wire `findCompatibleEntry`/`recordEntry`; expose `storedRequestedTasksIfSuperset`.
- `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/BuildTreeConfigurationCache.kt` — interface property.
- `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheAwareBuildTreeWorkGraphPreparer.kt` — filter synthesis.
- `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/fingerprint/ConfigurationCacheFingerprintController.kt` — `taskGraphAccessed()` event + `wasTaskGraphAccessed` flag.
- `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/BuildTreeModelControllerServices.kt` — register `ConfigurationCacheEnvironmentKey`.
- `platforms/core-configuration/configuration-cache/src/integTest/groovy/org/gradle/internal/cc/impl/ConfigurationCacheIntegrationTest.groovy` — Tests 2–7.

---

## Phase 1 — `ConfigurationCacheEnvironmentKey`

### Task 1: New type with unit test (env key excludes requested task names)

**Files:**
- Create: `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheEnvironmentKey.kt`
- Test: `platforms/core-configuration/configuration-cache/src/test/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheEnvironmentKeyTest.kt`

- [ ] **Step 1: Write the failing test**

Create `platforms/core-configuration/configuration-cache/src/test/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheEnvironmentKeyTest.kt`:

```kotlin
/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */

package org.gradle.internal.cc.impl

import org.gradle.api.internal.StartParameterInternal
import org.gradle.initialization.layout.BuildLayout
import org.gradle.internal.buildoption.DefaultInternalOptions
import org.gradle.internal.buildtree.RunTasksRequirements
import org.gradle.internal.buildtree.control.BuildModelParametersProvider
import org.gradle.internal.cc.impl.initialization.ConfigurationCacheStartParameter
import org.gradle.internal.encryption.EncryptionConfiguration
import org.gradle.internal.hash.HashCode
import org.gradle.internal.hash.Hashing
import org.gradle.internal.initialization.layout.BuildTreeLocations
import org.gradle.internal.scripts.DefaultScriptFileResolver
import org.gradle.test.fixtures.file.TestNameTestDirectoryProvider
import org.gradle.util.internal.EncryptionAlgorithm
import org.gradle.util.internal.SupportedEncryptionAlgorithm
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.CoreMatchers.not
import org.hamcrest.MatcherAssert.assertThat
import org.junit.Rule
import org.junit.Test


class ConfigurationCacheEnvironmentKeyTest {

    @JvmField
    @Rule
    val testDirectoryProvider = TestNameTestDirectoryProvider(javaClass)

    @Test
    fun `env key ignores requested task names`() {
        assertThat(
            envKeyStringFromStartParameter { setTaskNames(listOf("a", "b", "c")) },
            equalTo(envKeyStringFromStartParameter { setTaskNames(listOf("a")) })
        )
    }

    @Test
    fun `env key honours --offline`() {
        assertThat(
            envKeyStringFromStartParameter { isOffline = true },
            not(equalTo(envKeyStringFromStartParameter { }))
        )
    }

    @Test
    fun `env key honours excluded task names`() {
        assertThat(
            envKeyStringFromStartParameter { setExcludedTaskNames(listOf("foo")) },
            not(equalTo(envKeyStringFromStartParameter { }))
        )
    }

    private
    fun envKeyStringFromStartParameter(configure: StartParameterInternal.() -> Unit): String {
        val startParameter = StartParameterInternal().apply(configure)
        val internalOptions = DefaultInternalOptions(mapOf())
        return ConfigurationCacheEnvironmentKey(
            ConfigurationCacheStartParameter(
                BuildTreeLocations(BuildLayout(file("root"), null, DefaultScriptFileResolver())),
                startParameter,
                internalOptions,
                BuildModelParametersProvider.parameters(RunTasksRequirements(startParameter), internalOptions),
            ),
            RunTasksRequirements(startParameter),
            object : EncryptionConfiguration {
                override val encryptionKeyHashCode: HashCode get() = Hashing.newHasher().hash()
                override val isEncrypting: Boolean get() = false
                override val encryptionAlgorithm: EncryptionAlgorithm get() = SupportedEncryptionAlgorithm.getDefault()
            }
        ).string
    }

    private
    fun file(path: String) = testDirectoryProvider.file(path)
}
```

- [ ] **Step 2: Run test to verify it fails**

Run:
```bash
./gradlew :configuration-cache:test --tests "org.gradle.internal.cc.impl.ConfigurationCacheEnvironmentKeyTest"
```
Expected: compile error — `ConfigurationCacheEnvironmentKey` does not exist.

- [ ] **Step 3: Create `ConfigurationCacheEnvironmentKey`**

Create `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheEnvironmentKey.kt`:

```kotlin
/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */

package org.gradle.internal.cc.impl

import org.gradle.internal.buildtree.BuildActionModelRequirements
import org.gradle.internal.cc.impl.initialization.ConfigurationCacheStartParameter
import org.gradle.internal.encryption.EncryptionConfiguration
import org.gradle.internal.extensions.stdlib.unsafeLazy
import org.gradle.internal.hash.Hasher
import org.gradle.internal.hash.Hashing
import org.gradle.internal.service.scopes.Scope
import org.gradle.internal.service.scopes.ServiceScope
import org.gradle.util.GradleVersion
import org.gradle.util.internal.GFileUtils.relativePathOf
import java.io.File


/**
 * Sibling of [ConfigurationCacheKey] that hashes every component except the
 * requested task names. Used to scope the superset index so that only entries
 * sharing the same environment (Gradle version, included builds, encryption,
 * excluded tasks, etc.) are considered when looking for a superset match.
 *
 * Hash inputs are intentionally duplicated with [ConfigurationCacheKey] for v1.
 * Any new factor added to [ConfigurationCacheKey] must also be added here.
 */
@ServiceScope(Scope.BuildTree::class)
internal
class ConfigurationCacheEnvironmentKey(
    private val startParameter: ConfigurationCacheStartParameter,
    private val buildActionRequirements: BuildActionModelRequirements,
    private val encryptionConfiguration: EncryptionConfiguration
) {

    val string: String by unsafeLazy {
        Hashing.md5().newHasher().apply {
            putEnvironmentComponents()
        }.hash().toCompactString()
    }

    override fun toString() = string

    override fun hashCode(): Int = string.hashCode()

    override fun equals(other: Any?): Boolean = (other as? ConfigurationCacheEnvironmentKey)?.string == string

    private
    fun Hasher.putEnvironmentComponents() {
        putString(GradleVersion.current().version)
        putAll(
            startParameter.includedBuilds.map {
                relativePathOf(it, startParameter.buildTreeRootDirectory)
            }
        )
        buildActionRequirements.appendKeyTo(this)

        // Excluded tasks belong to the environment (per spec §1: any -x difference
        // forces exact-match scope; the index never has to consider it for supersets).
        val excludedTaskNames = startParameter.excludedTaskNames
        putAll(excludedTaskNames)

        // Relative project/current dir matters when excludes contain relative names.
        if (excludedTaskNames.any { !it.startsWith(':') }) {
            val projectDir = startParameter.projectDirectory
            if (projectDir != null) {
                putString(relativePathOf(projectDir, startParameter.buildTreeRootDirectory))
            } else {
                relativeChildPathOrNull(
                    startParameter.currentDirectory,
                    startParameter.buildTreeRootDirectory
                )?.let(::putString)
            }
        }

        putBoolean(startParameter.isOffline)
        putBoolean(startParameter.isIsolatedProjects)
        putBuildScan()
        putDevelocityUrl()
        putDevelocityPluginVersion()
        putBoolean(encryptionConfiguration.isEncrypting)
        putHash(encryptionConfiguration.encryptionKeyHashCode)
        putBoolean(startParameter.isDeduplicatingStrings)
        putBoolean(startParameter.isFineGrainedPropertyTracking)
        putBoolean(startParameter.isIntegrityCheckEnabled)
    }

    private
    fun Hasher.putBuildScan() {
        putByte(
            startParameter.run {
                when {
                    isNoBuildScan -> 0
                    isBuildScan -> 1
                    else -> 3
                }
            }
        )
    }

    private
    fun Hasher.putDevelocityUrl() {
        startParameter.develocityUrl?.let(::putString)
    }

    private
    fun Hasher.putDevelocityPluginVersion() {
        startParameter.develocityPluginVersion?.let(::putString)
    }

    private
    fun Hasher.putAll(list: Collection<String>) {
        putInt(list.size)
        list.forEach(::putString)
    }

    private
    fun relativeChildPathOrNull(target: File, base: File): String? =
        relativePathOf(target, base).takeIf { !it.startsWith('.') }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run:
```bash
./gradlew :configuration-cache:test --tests "org.gradle.internal.cc.impl.ConfigurationCacheEnvironmentKeyTest"
```
Expected: all 3 tests PASS.

- [ ] **Step 5: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheEnvironmentKey.kt \
        platforms/core-configuration/configuration-cache/src/test/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheEnvironmentKeyTest.kt
git commit -m "$(cat <<'EOF'
feat(cc): add ConfigurationCacheEnvironmentKey

Introduces a sibling to ConfigurationCacheKey that hashes the same inputs
except requestedTaskNames. Foundation for superset cache lookup.

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

### Task 2: Register `ConfigurationCacheEnvironmentKey` as a service

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/BuildTreeModelControllerServices.kt:159` (add registration alongside `ConfigurationCacheKey`)

- [ ] **Step 1: Add the registration**

In `BuildTreeModelControllerServices.kt`, find the line `add(ConfigurationCacheKey::class.java)` (~line 159) and add a sibling line right after it:

```kotlin
            add(ConfigurationCacheKey::class.java)
            add(ConfigurationCacheEnvironmentKey::class.java)
```

- [ ] **Step 2: Verify compiles**

Run:
```bash
./gradlew :configuration-cache:compileKotlin
```
Expected: BUILD SUCCESSFUL.

- [ ] **Step 3: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/BuildTreeModelControllerServices.kt
git commit -m "$(cat <<'EOF'
feat(cc): register ConfigurationCacheEnvironmentKey service

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

---

## Phase 2 — Superset index data + serialization

### Task 3: `IndexedVariant`, `CompatibleEntry`, and superset selection logic (pure functions, fully unit-tested)

**Files:**
- Create: `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/SupersetIndex.kt`
- Create: `platforms/core-configuration/configuration-cache/src/test/kotlin/org/gradle/internal/cc/impl/SupersetIndexTest.kt`

- [ ] **Step 1: Write the failing test**

Create `platforms/core-configuration/configuration-cache/src/test/kotlin/org/gradle/internal/cc/impl/SupersetIndexTest.kt`:

```kotlin
/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */

package org.gradle.internal.cc.impl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test


class SupersetIndexTest {

    @Test
    fun `exact match preferred over strict superset`() {
        val variants = listOf(
            IndexedVariant("v1", listOf("a"), taskGraphAccessed = false),
            IndexedVariant("v2", listOf("a", "b", "c"), taskGraphAccessed = false)
        )
        val chosen = SupersetIndex.selectBestMatch(variants, requested = listOf("a"))
        assertEquals("v1", chosen?.fullKey)
    }

    @Test
    fun `smallest superset wins when no exact match`() {
        val variants = listOf(
            IndexedVariant("big", listOf("a", "b", "c", "d"), taskGraphAccessed = false),
            IndexedVariant("small", listOf("a", "b"), taskGraphAccessed = false)
        )
        val chosen = SupersetIndex.selectBestMatch(variants, requested = listOf("a"))
        assertEquals("small", chosen?.fullKey)
    }

    @Test
    fun `non-superset variants are ignored`() {
        val variants = listOf(
            IndexedVariant("v1", listOf("x", "y"), taskGraphAccessed = false)
        )
        assertNull(SupersetIndex.selectBestMatch(variants, requested = listOf("a")))
    }

    @Test
    fun `flagged variant is exact-match only`() {
        val flagged = IndexedVariant("flagged", listOf("a", "b", "c"), taskGraphAccessed = true)
        // Superset request: flagged should be excluded.
        assertNull(SupersetIndex.selectBestMatch(listOf(flagged), requested = listOf("a")))
        // Exact request: flagged should match.
        val chosen = SupersetIndex.selectBestMatch(listOf(flagged), requested = listOf("a", "b", "c"))
        assertEquals("flagged", chosen?.fullKey)
    }

    @Test
    fun `set semantics ignore duplicates and ordering`() {
        val variants = listOf(
            IndexedVariant("v1", listOf("c", "a", "b"), taskGraphAccessed = false)
        )
        val chosen = SupersetIndex.selectBestMatch(variants, requested = listOf("a", "a", "b"))
        assertEquals("v1", chosen?.fullKey)
    }

    @Test
    fun `empty variant list returns null`() {
        assertNull(SupersetIndex.selectBestMatch(emptyList(), requested = listOf("a")))
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run:
```bash
./gradlew :configuration-cache:test --tests "org.gradle.internal.cc.impl.SupersetIndexTest"
```
Expected: compile error — `IndexedVariant`, `SupersetIndex` undefined.

- [ ] **Step 3: Create `SupersetIndex.kt`**

Create `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/SupersetIndex.kt`:

```kotlin
/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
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
 * Pure selection logic for the superset index. No I/O — see [SupersetIndexFile]
 * for persistence.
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
```

- [ ] **Step 4: Run test to verify it passes**

Run:
```bash
./gradlew :configuration-cache:test --tests "org.gradle.internal.cc.impl.SupersetIndexTest"
```
Expected: all 6 tests PASS.

- [ ] **Step 5: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/SupersetIndex.kt \
        platforms/core-configuration/configuration-cache/src/test/kotlin/org/gradle/internal/cc/impl/SupersetIndexTest.kt
git commit -m "$(cat <<'EOF'
feat(cc): add SupersetIndex selection logic

Pure selection function with TDD coverage of exact-match preference,
smallest-superset selection, taskGraphAccessed exclusion, and set semantics.

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

### Task 4: Index file persistence (read + write + version + dirty rewrite)

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/SupersetIndex.kt` (add file I/O)
- Modify: `platforms/core-configuration/configuration-cache/src/test/kotlin/org/gradle/internal/cc/impl/SupersetIndexTest.kt` (add round-trip tests)

- [ ] **Step 1: Add the failing tests**

Append to `SupersetIndexTest.kt` (above the closing `}`):

```kotlin

    @Test
    fun `round trip preserves variants`() {
        val tmp = java.io.File.createTempFile("supersetIndex", ".bin").also { it.deleteOnExit() }
        val file = SupersetIndexFile(tmp)
        val variants = listOf(
            IndexedVariant("k1", listOf("a", "b"), taskGraphAccessed = false),
            IndexedVariant("k2", listOf("a"), taskGraphAccessed = true)
        )
        file.write(variants)
        assertEquals(variants, file.read())
    }

    @Test
    fun `missing file reads as empty list`() {
        val tmp = java.io.File.createTempFile("supersetIndex", ".bin").also {
            it.delete()
            it.deleteOnExit()
        }
        assertEquals(emptyList<IndexedVariant>(), SupersetIndexFile(tmp).read())
    }

    @Test
    fun `unknown format version reads as empty list`() {
        val tmp = java.io.File.createTempFile("supersetIndex", ".bin").also { it.deleteOnExit() }
        // Write a single byte that won't match magic header.
        tmp.writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x00))
        assertEquals(emptyList<IndexedVariant>(), SupersetIndexFile(tmp).read())
    }
```

- [ ] **Step 2: Run tests to verify they fail**

Run:
```bash
./gradlew :configuration-cache:test --tests "org.gradle.internal.cc.impl.SupersetIndexTest"
```
Expected: compile error — `SupersetIndexFile` undefined.

- [ ] **Step 3: Add `SupersetIndexFile` to `SupersetIndex.kt`**

Append to `SupersetIndex.kt`:

```kotlin

/**
 * Persistence for [IndexedVariant] lists. File format:
 *   magic: 4 bytes ("CCSI" = Configuration Cache Superset Index)
 *   formatVersion: int
 *   count: int
 *   for each variant:
 *     fullKey: UTF
 *     requestedTasks: int count + UTF entries
 *     taskGraphAccessed: boolean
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
            return emptyList()
        } catch (_: java.io.EOFException) {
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
```

- [ ] **Step 4: Run tests to verify they pass**

Run:
```bash
./gradlew :configuration-cache:test --tests "org.gradle.internal.cc.impl.SupersetIndexTest"
```
Expected: all 9 tests PASS.

- [ ] **Step 5: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/SupersetIndex.kt \
        platforms/core-configuration/configuration-cache/src/test/kotlin/org/gradle/internal/cc/impl/SupersetIndexTest.kt
git commit -m "$(cat <<'EOF'
feat(cc): persist superset index to disk

Versioned binary format with graceful degradation on missing file
or format mismatch.

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

---

## Phase 3 — Repository API

### Task 5: Add `findCompatibleEntry` / `recordEntry` to `ConfigurationCacheRepository`

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheRepository.kt`

- [ ] **Step 1: Add the new methods**

In `ConfigurationCacheRepository.kt`, add these methods inside the class body (after `fun forKey(...)` at line 63):

```kotlin
    fun findCompatibleEntry(
        environmentKey: ConfigurationCacheEnvironmentKey,
        requestedTasks: List<String>,
        accessTime: (File) -> Long = fileAccessTimeJournal::getLastAccessTime
    ): CompatibleEntry? {
        // v1 args-or-exclusion guard: any token starting with '-' falls back to exact-match path.
        if (requestedTasks.any { it.startsWith("-") }) return null

        return cache.withFileLock(Supplier {
            val indexFile = SupersetIndexFile(indexFileFor(environmentKey))
            val variants = indexFile.read().toMutableList()
            if (variants.isEmpty()) return@Supplier null

            var dirty = false
            while (true) {
                val chosen = pickWithTieBreak(variants, requestedTasks, accessTime) ?: break
                val dir = dirForEntry(chosen.fullKey)
                if (dir.exists()) {
                    if (dirty) indexFile.write(variants)
                    return@Supplier CompatibleEntry(chosen.fullKey, chosen.requestedTasks)
                }
                variants.remove(chosen)
                dirty = true
            }
            if (dirty) indexFile.write(variants)
            null
        })
    }

    fun recordEntry(
        environmentKey: ConfigurationCacheEnvironmentKey,
        fullKey: String,
        requestedTasks: List<String>,
        taskGraphAccessed: Boolean
    ) {
        if (requestedTasks.any { it.startsWith("-") }) return
        cache.withFileLock(Supplier {
            val indexFile = SupersetIndexFile(indexFileFor(environmentKey))
            val variants = indexFile.read().toMutableList()
            variants.removeIf { it.fullKey == fullKey }
            variants.add(IndexedVariant(fullKey, requestedTasks, taskGraphAccessed))
            indexFile.write(variants)
        })
    }

    private
    fun pickWithTieBreak(
        variants: List<IndexedVariant>,
        requested: List<String>,
        accessTime: (File) -> Long
    ): IndexedVariant? {
        val chosen = SupersetIndex.selectBestMatch(variants, requested) ?: return null
        // For non-exact matches at the same size, prefer most-recently-accessed.
        val isExact = chosen.requestedTasks.toSet() == requested.toSet()
        if (isExact) return chosen
        val tieSize = chosen.requestedTasks.size
        return variants
            .filter { !it.taskGraphAccessed && it.requestedTasks.size == tieSize && requested.toSet().all { t -> t in it.requestedTasks } }
            .maxByOrNull { accessTime(dirForEntry(it.fullKey)) }
            ?: chosen
    }

    private
    fun indexFileFor(environmentKey: ConfigurationCacheEnvironmentKey): File =
        cache.baseDir.resolve("index").resolve("${environmentKey.string}.bin")
```

- [ ] **Step 2: Verify compilation**

Run:
```bash
./gradlew :configuration-cache:compileKotlin
```
Expected: BUILD SUCCESSFUL.

- [ ] **Step 3: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheRepository.kt
git commit -m "$(cat <<'EOF'
feat(cc): add findCompatibleEntry/recordEntry to repository

Locked across both find and load via cache.withFileLock. Self-heals
missing entry dirs by dropping stale rows from the index.

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

### Task 6: Exclude `index/` directory from LRU cleanup

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheRepository.kt`

- [ ] **Step 1: Wrap the cleanup files-finder**

In `ConfigurationCacheRepository.kt`, replace the existing `cleanupEligibleFilesFinder()` private method (~line 299) with:

```kotlin
    private
    fun cleanupEligibleFilesFinder(): FilesFinder {
        val delegate = SingleDepthFilesFinder(cleanupDepth)
        return FilesFinder { baseDir ->
            delegate.find(baseDir).filter { it.name != INDEX_DIR_NAME }
        }
    }
```

And add a companion-style constant near the top of the class body (just after the constructor parameter list, before `fun forKey`):

```kotlin
    private companion object {
        private const val INDEX_DIR_NAME = "index"
    }
```

Then update `indexFileFor` from Task 5 to use the constant:

```kotlin
    private
    fun indexFileFor(environmentKey: ConfigurationCacheEnvironmentKey): File =
        cache.baseDir.resolve(INDEX_DIR_NAME).resolve("${environmentKey.string}.bin")
```

- [ ] **Step 2: Verify compilation**

Run:
```bash
./gradlew :configuration-cache:compileKotlin
```
Expected: BUILD SUCCESSFUL.

- [ ] **Step 3: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheRepository.kt
git commit -m "$(cat <<'EOF'
feat(cc): exclude superset index dir from LRU cleanup

Index files are tiny and self-heal via dir-existence checks on read;
no need for the daily LRU sweep to evict them.

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

---

## Phase 4 — Task-graph access tracking

### Task 7: Add `taskGraphAccessed()` event to `ConfigurationCacheFingerprintController`

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/fingerprint/ConfigurationCacheFingerprintController.kt`

- [ ] **Step 1: Add a thread-safe flag**

Open `ConfigurationCacheFingerprintController.kt` and add these inside the class body (near the other private state, around line 90):

```kotlin
    private val taskGraphAccessedFlag = java.util.concurrent.atomic.AtomicBoolean(false)

    fun taskGraphAccessed() {
        taskGraphAccessedFlag.set(true)
    }

    val wasTaskGraphAccessed: Boolean
        get() = taskGraphAccessedFlag.get()
```

- [ ] **Step 2: Verify compilation**

Run:
```bash
./gradlew :configuration-cache:compileKotlin
```
Expected: BUILD SUCCESSFUL.

- [ ] **Step 3: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/fingerprint/ConfigurationCacheFingerprintController.kt
git commit -m "$(cat <<'EOF'
feat(cc): track task-graph access for superset eligibility

Adds a single boolean flag on the fingerprint controller. The wrapper
(next commit) calls taskGraphAccessed() when user code reads or mutates
the task graph.

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

### REVISION NOTE — Tasks 8 and 9 (narrowed scope, option 4)

The original Task 8/9 plan called for wrapping `TaskExecutionGraphInternal` at the `Gradle.getTaskGraph()` boundary via `CrossBuildConfigurationReportingGradle`. Investigation during execution revealed:

- `CrossBuildConfigurationReportingGradle` is only installed when the `org.gradle.internal.isolated-projects.report-cross-build-access` internal option is true (defaults to false), so wrapping there does NOT activate in normal CC operation.
- The right service-level install point for a `TaskExecutionGraphInternal` decorator lives in `BuildScopeServices.createTaskExecutionGraph` (subprojects/core), which is outside CC's modification scope for v1.
- `whenReady` and `addTaskExecutionGraphListener` in `DefaultTaskExecutionGraph` deliberately do NOT route through `notifyListenerRegistration` (the existing `BuildScopeListenerRegistrationListener` hook), only `beforeTask` / `afterTask` / `addTaskExecutionListener` do. Adding `notifyListenerRegistration` calls to `whenReady` would change behavior of unrelated CC warnings.

Narrowed scope adopted (per user decision, "option 4"):

- **Tracked**: `beforeTask` / `afterTask` / `addTaskExecutionListener` user-code registrations, via the existing `BuildScopeListenerRegistrationListener` event. Hook: register `ConfigurationCacheFingerprintController` (or a thin adapter) as a `BuildScopeListenerRegistrationListener` listener.
- **NOT tracked (v1 gap)**: `whenReady` and `addTaskExecutionGraphListener` user-code registrations. This is the principal silent-wrongness risk for v1 and is documented in the spec §1.5 and the wrapper class KDoc.
- **NOT tracked (justified)**: Direct queries (`hasTask`, `findTask`, `getAllTasks`, `getFilteredTasks`, `getDependencies`, `size`, `hasScheduledWork`, `collectScheduledWork`). Justified in spec §1.5: at configuration time, these return empty/null because `populate()` hasn't fired; inside listener callbacks they're already covered by the registration check.

The `TaskGraphAccessTrackingTaskExecutionGraph` wrapper class is **kept** as dead code for future v2 wiring (when a proper service-level decoration lands). Task 8 is revised to trim its overrides to the listener-registration set only, with strong KDoc citing the rationale.

Task 9 is replaced with a new approach: register `ConfigurationCacheFingerprintController` as a `BuildScopeListenerRegistrationListener` listener via the `ListenerManager` for that scope, and flip the flag in `onBuildScopeListenerRegistration`.

### Task 8: Create `TaskGraphAccessTrackingTaskExecutionGraph` wrapper

**Files:**
- Create: `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/fingerprint/TaskGraphAccessTrackingTaskExecutionGraph.kt`

- [ ] **Step 1: Create the wrapper class**

Create the file with:

```kotlin
/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */

package org.gradle.internal.cc.impl.fingerprint

import groovy.lang.Closure
import org.gradle.api.Action
import org.gradle.api.Task
import org.gradle.api.execution.TaskExecutionGraph
import org.gradle.api.execution.TaskExecutionGraphListener
import org.gradle.execution.plan.FinalizedExecutionPlan
import org.gradle.execution.plan.ScheduledWork
import org.gradle.execution.taskgraph.TaskExecutionGraphExecutionListener
import org.gradle.execution.taskgraph.TaskExecutionGraphInternal
import org.gradle.internal.InternalListener
import org.gradle.internal.build.ExecutionResult


/**
 * Forwards everything to [delegate]. On any method call that represents
 * user-code observation of the populated task graph, notifies [onAccess].
 *
 * Internal-only callers (those registering listeners marked [InternalListener])
 * are skipped so that CC's own queries don't trigger the flag.
 *
 * Spec §1.5.
 */
internal
class TaskGraphAccessTrackingTaskExecutionGraph(
    private val delegate: TaskExecutionGraphInternal,
    private val onAccess: () -> Unit
) : TaskExecutionGraphInternal {

    private fun markAccess() = onAccess()

    private fun markIfNotInternal(listener: Any) {
        if (listener !is InternalListener) markAccess()
    }

    override fun whenReady(closure: Closure<*>) {
        markAccess()
        delegate.whenReady(closure)
    }

    override fun whenReady(action: Action<TaskExecutionGraph>) {
        markIfNotInternal(action)
        delegate.whenReady(action)
    }

    override fun addTaskExecutionGraphListener(listener: TaskExecutionGraphListener) {
        markIfNotInternal(listener)
        delegate.addTaskExecutionGraphListener(listener)
    }

    override fun removeTaskExecutionGraphListener(listener: TaskExecutionGraphListener) {
        delegate.removeTaskExecutionGraphListener(listener)
    }

    override fun addExecutionListener(listener: TaskExecutionGraphExecutionListener) {
        markIfNotInternal(listener)
        delegate.addExecutionListener(listener)
    }

    override fun removeExecutionListener(listener: TaskExecutionGraphExecutionListener) {
        delegate.removeExecutionListener(listener)
    }

    @Suppress("DEPRECATION")
    override fun addTaskExecutionListener(listener: org.gradle.api.execution.TaskExecutionListener) {
        markIfNotInternal(listener)
        delegate.addTaskExecutionListener(listener)
    }

    @Suppress("DEPRECATION")
    override fun removeTaskExecutionListener(listener: org.gradle.api.execution.TaskExecutionListener) {
        delegate.removeTaskExecutionListener(listener)
    }

    override fun beforeTask(closure: Closure<*>) {
        markAccess()
        delegate.beforeTask(closure)
    }

    override fun beforeTask(action: Action<Task>) {
        markIfNotInternal(action)
        delegate.beforeTask(action)
    }

    override fun afterTask(closure: Closure<*>) {
        markAccess()
        delegate.afterTask(closure)
    }

    override fun afterTask(action: Action<Task>) {
        markIfNotInternal(action)
        delegate.afterTask(action)
    }

    override fun hasTask(task: Task): Boolean {
        markAccess()
        return delegate.hasTask(task)
    }

    override fun hasTask(path: String): Boolean {
        markAccess()
        return delegate.hasTask(path)
    }

    override fun findTask(path: String): Task? {
        markAccess()
        return delegate.findTask(path)
    }

    override fun getAllTasks(): MutableList<Task> {
        markAccess()
        return delegate.allTasks
    }

    override fun getFilteredTasks(): MutableSet<Task> {
        markAccess()
        return delegate.filteredTasks
    }

    override fun size(): Int = delegate.size()

    override fun hasScheduledWork(): Boolean = delegate.hasScheduledWork()

    override fun collectScheduledWork(): ScheduledWork = delegate.collectScheduledWork()

    override fun populate(plan: FinalizedExecutionPlan) = delegate.populate(plan)

    override fun execute(plan: FinalizedExecutionPlan): ExecutionResult<Void> = delegate.execute(plan)

    override fun resetState() = delegate.resetState()

    @Suppress("DEPRECATION")
    override fun getLegacyTaskListenerBroadcast(): org.gradle.api.execution.TaskExecutionListener =
        delegate.legacyTaskListenerBroadcast
}
```

- [ ] **Step 2: Verify compilation**

Run:
```bash
./gradlew :configuration-cache:compileKotlin
```
Expected: BUILD SUCCESSFUL. If any method signatures mismatch (e.g. `getAllTasks` returns `List<Task>` vs `MutableList<Task>`), adjust to match `TaskExecutionGraphInternal`/`TaskExecutionGraph` actual signatures.

- [ ] **Step 3: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/fingerprint/TaskGraphAccessTrackingTaskExecutionGraph.kt
git commit -m "$(cat <<'EOF'
feat(cc): task-graph access tracking wrapper

Forwards to delegate; flags user-code listener registrations and direct
graph queries via onAccess callback. Internal listeners (CC itself) are
skipped via the InternalListener marker.

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

### Task 9: Wire the wrapper into store-mode `Gradle.getTaskGraph()`

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/CrossBuildConfigurationReportingGradle.kt:128` (the `getTaskGraph` override)

This is the lowest-disruption installation point. We will wrap the returned graph with the access-tracker, but only when CC is in store mode. The tracker is acquired from the host's `ConfigurationCacheFingerprintController` service.

- [ ] **Step 1: Inject the controller and wrap the returned graph**

Read the constructor and `getTaskGraph` override of `CrossBuildConfigurationReportingGradle.kt`. Add a nullable controller parameter (default null) so existing callers don't break:

```kotlin
internal
class CrossBuildConfigurationReportingGradle(
    gradle: GradleInternal,
    private val referrer: GradleInternal,
    private val ipProblems: IsolatedProjectsProblemsReporter,
    private val taskGraphAccessTracker: (() -> Unit)? = null
) : GradleInternal {
```

Then in `getTaskGraph()`:

```kotlin
    override fun getTaskGraph(): TaskExecutionGraphInternal {
        onBuildMutableStateAccess("getTaskGraph")
        val raw = delegate.taskGraph
        return if (taskGraphAccessTracker != null) {
            TaskGraphAccessTrackingTaskExecutionGraph(raw, taskGraphAccessTracker)
        } else {
            raw
        }
    }
```

Add the import: `import org.gradle.internal.cc.impl.fingerprint.TaskGraphAccessTrackingTaskExecutionGraph`.

- [ ] **Step 2: Pass the tracker callback at construction sites**

Find the construction sites of `CrossBuildConfigurationReportingGradle`:

```bash
grep -rn "CrossBuildConfigurationReportingGradle(" /Users/ttresansky/Projects/gradle-worktrees/master/platforms/core-configuration/configuration-cache/src/main/kotlin/
```

At each store-mode construction site, pass `{ fingerprintController.taskGraphAccessed() }` as the fourth argument. Sites that aren't store-mode (load-mode, isolated-projects-only) leave the parameter as `null`.

- [ ] **Step 3: Verify compilation**

Run:
```bash
./gradlew :configuration-cache:compileKotlin
```
Expected: BUILD SUCCESSFUL.

- [ ] **Step 4: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/CrossBuildConfigurationReportingGradle.kt
git commit -m "$(cat <<'EOF'
feat(cc): wire task-graph access tracker into store-mode Gradle

The wrapper is only installed when a callback is supplied — production
code passes a callback that pings the fingerprint controller; load-mode
and tests can leave it null.

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

---

## Phase 5 — `DefaultConfigurationCache` integration

### Task 10: Expose `storedRequestedTasksIfSuperset` on `BuildTreeConfigurationCache`

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/BuildTreeConfigurationCache.kt`

- [ ] **Step 1: Add property to interface**

Find the file:

```bash
grep -rln "interface BuildTreeConfigurationCache" /Users/ttresansky/Projects/gradle-worktrees/master/
```

Add to the interface:

```kotlin
    /**
     * If the loaded entry's stored task list is a strict superset of the current
     * request, returns the stored list. Returns null for cold miss, store, exact
     * match, or partial-load (Update). Used by the work-graph preparer to
     * synthesize filters dropping stored-but-not-requested tasks (spec §6).
     */
    val storedRequestedTasksIfSuperset: List<String>?
```

- [ ] **Step 2: Add property to implementation**

In `DefaultConfigurationCache.kt`, add near the other lateinit/lazy state (around line 137):

```kotlin
    private
    var supersetStoredTasks: List<String>? = null

    override val storedRequestedTasksIfSuperset: List<String>?
        get() = supersetStoredTasks
```

- [ ] **Step 3: Verify compilation**

Run:
```bash
./gradlew :configuration-cache:compileKotlin
```
Expected: BUILD SUCCESSFUL.

- [ ] **Step 4: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/BuildTreeConfigurationCache.kt \
        platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/DefaultConfigurationCache.kt
git commit -m "$(cat <<'EOF'
feat(cc): expose storedRequestedTasksIfSuperset on BuildTreeConfigurationCache

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

### Task 11: Wire `findCompatibleEntry` into `DefaultConfigurationCache`

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/DefaultConfigurationCache.kt`

- [ ] **Step 1: Inject `ConfigurationCacheEnvironmentKey` into the constructor**

In the primary constructor parameter list (around line 91 where `cacheKey: ConfigurationCacheKey` is declared), add:

```kotlin
    private val environmentKey: ConfigurationCacheEnvironmentKey,
```

- [ ] **Step 2: Compute the effective store key lazily**

Replace the existing `storeDelegate`:

```kotlin
    private val storeDelegate = lazy { cacheRepository.forKey(cacheKey.string) }
    private val store by storeDelegate
```

with:

```kotlin
    private
    val effectiveStoreKey: String by lazy {
        val requested = startParameter.requestedTaskNames
        val candidate = cacheRepository.findCompatibleEntry(environmentKey, requested)
        if (candidate != null) {
            // Strict superset → stash for preparer. Exact match → null (no filtering).
            val isExact = candidate.storedRequestedTasks.toSet() == requested.toSet()
            if (!isExact) supersetStoredTasks = candidate.storedRequestedTasks
            candidate.fullKey
        } else {
            cacheKey.string
        }
    }

    private val storeDelegate = lazy { cacheRepository.forKey(effectiveStoreKey) }
    private val store by storeDelegate
```

- [ ] **Step 3: Verify compilation**

Run:
```bash
./gradlew :configuration-cache:compileKotlin
```
Expected: BUILD SUCCESSFUL.

- [ ] **Step 4: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/DefaultConfigurationCache.kt
git commit -m "$(cat <<'EOF'
feat(cc): route store lookup through findCompatibleEntry

When a superset match is found, the entry's fullKey replaces cacheKey
for the store reference, and the stored task list is stashed for the
work-graph preparer.

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

### Task 12: Call `recordEntry` after successful store

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/DefaultConfigurationCache.kt`

- [ ] **Step 1: Hook the store-completion path**

In `commitCacheEntry` (around line 396), at the end of the function after `updateMostRecentEntry(entryId)`:

```kotlin
        updateMostRecentEntry(entryId)
        cacheRepository.recordEntry(
            environmentKey,
            cacheKey.string,
            startParameter.requestedTaskNames,
            cacheFingerprintController.wasTaskGraphAccessed
        )
```

- [ ] **Step 2: Verify compilation**

Run:
```bash
./gradlew :configuration-cache:compileKotlin
```
Expected: BUILD SUCCESSFUL.

- [ ] **Step 3: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/DefaultConfigurationCache.kt
git commit -m "$(cat <<'EOF'
feat(cc): record store completions to superset index

After a successful commitCacheEntry, the index gains an IndexedVariant
keyed by the full cacheKey, with the current request's task list and
the wasTaskGraphAccessed flag.

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

### Task 13: Handle fingerprint-failure → fresh store (Q6: no walking)

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/DefaultConfigurationCache.kt`

When `findCompatibleEntry` returns a hit but `checkFingerprint` then comes back `Invalid`, today's flow already proceeds to `Store`. But the `store` reference is bound to the chosen `fullKey`, NOT to `cacheKey.string` where a fresh store should land. We need to flip back.

- [ ] **Step 1: Re-bind to cacheKey on fingerprint miss**

In `determineBasicCacheAction()`, locate the `CheckedFingerprint.Invalid` branch (around line 474). Just before `Store.withDescription(description)`, clear the superset stash and reset the store delegate to `cacheKey.string`:

```kotlin
                is CheckedFingerprint.Invalid -> {
                    val description = formatBootstrapSummary(
                        "%s as configuration cache cannot be reused because %s.",
                        buildActionModelRequirements.actionDisplayName.capitalizedDisplayName,
                        checkedFingerprint.reason.render()
                    )
                    logBootstrapSummary(description)
                    // If we routed to a superset entry but its fingerprint is invalid,
                    // fall back to a fresh store at cacheKey.string (spec Q6).
                    supersetStoredTasks = null
                    Store.withDescription(description)
                }
```

Note: `effectiveStoreKey` is a `lazy` already-computed value. To make the fallback take effect, change `effectiveStoreKey` to a `var` that can be reset, and the `storeDelegate` to be reconstructed:

Replace the block from Task 11 with:

```kotlin
    private
    var effectiveStoreKeyValue: String? = null

    private
    val effectiveStoreKey: String
        get() = effectiveStoreKeyValue ?: run {
            val requested = startParameter.requestedTaskNames
            val candidate = cacheRepository.findCompatibleEntry(environmentKey, requested)
            val key = if (candidate != null) {
                if (candidate.storedRequestedTasks.toSet() != requested.toSet()) {
                    supersetStoredTasks = candidate.storedRequestedTasks
                }
                candidate.fullKey
            } else {
                cacheKey.string
            }
            effectiveStoreKeyValue = key
            key
        }

    private fun resetEffectiveStoreKeyToColdStore() {
        effectiveStoreKeyValue = cacheKey.string
        supersetStoredTasks = null
    }

    private val storeDelegate = lazy { cacheRepository.forKey(effectiveStoreKey) }
    private val store by storeDelegate
```

But `storeDelegate` is also `lazy`. If it's already been materialized (the `Invalid` decision required reading it for fingerprint check), we can't redirect it. The simplest fix: invoke `cacheRepository.forKey(cacheKey.string)` directly when storing after a fingerprint miss, instead of relying on `store`. Find each `store.useForStore` call inside the `Store`/`Update`/`commitCacheEntry` paths and replace them with calls that use the freshly resolved key.

Pragmatic alternative: invalidate the lazy by introducing a small method `freshStore(): ConfigurationCacheStateStore` that returns `cacheRepository.forKey(cacheKey.string)` when `supersetStoredTasks == null` after fingerprint failure was processed, else returns `store`.

- [ ] **Step 2: Implement `freshStore()` helper**

In `DefaultConfigurationCache.kt`:

```kotlin
    private
    var supersetMissFallback = false

    private
    val storeForWriting: ConfigurationCacheStateStore
        get() = if (supersetMissFallback) {
            cacheRepository.forKey(cacheKey.string)
        } else {
            store
        }
```

Update the `Invalid` branch:

```kotlin
                is CheckedFingerprint.Invalid -> {
                    val description = formatBootstrapSummary(...)
                    logBootstrapSummary(description)
                    if (supersetStoredTasks != null) {
                        // Superset entry was selected but its fingerprint is stale.
                        supersetStoredTasks = null
                        supersetMissFallback = true
                    }
                    Store.withDescription(description)
                }
```

Then replace `store.useForStore { ... }` in `commitCacheEntry` and `saveWorkGraph` with `storeForWriting.useForStore { ... }`.

- [ ] **Step 3: Verify compilation**

Run:
```bash
./gradlew :configuration-cache:compileKotlin
```
Expected: BUILD SUCCESSFUL.

- [ ] **Step 4: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/DefaultConfigurationCache.kt
git commit -m "$(cat <<'EOF'
feat(cc): on superset-entry fingerprint miss, fall back to cold store

Per spec Q6: do not walk to another superset candidate. Reroute writes
to a fresh store at cacheKey.string.

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

---

## Phase 6 — Work-graph pruning

### Task 14: Add filter synthesis to `ConfigurationCacheAwareBuildTreeWorkGraphPreparer`

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheAwareBuildTreeWorkGraphPreparer.kt`

- [ ] **Step 1: Expand the class**

Replace the entire file body with:

```kotlin
/*
 * Copyright 2022 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */

package org.gradle.internal.cc.impl

import org.gradle.api.internal.StartParameterInternal
import org.gradle.execution.selection.BuildTaskSelector
import org.gradle.internal.build.BuildStateRegistry
import org.gradle.internal.buildtree.BuildTreeWorkGraph
import org.gradle.internal.buildtree.BuildTreeWorkGraphPreparer
import org.gradle.internal.buildtree.DefaultBuildTreeWorkGraphPreparer


class ConfigurationCacheAwareBuildTreeWorkGraphPreparer(
    private val buildRegistry: BuildStateRegistry,
    private val taskSelector: BuildTaskSelector,
    private val startParameter: StartParameterInternal,
    private val cache: BuildTreeConfigurationCache
) : BuildTreeWorkGraphPreparer {

    private val delegate = DefaultBuildTreeWorkGraphPreparer(buildRegistry, taskSelector)

    override fun prepareToScheduleTasks(workGraph: BuildTreeWorkGraph.Builder) {
        if (!cache.isLoaded) {
            delegate.prepareToScheduleTasks(workGraph)
            return
        }
        val storedTasks = cache.storedRequestedTasksIfSuperset ?: return
        val requestedTasks = startParameter.taskNames.toSet()
        val tasksToFilter = storedTasks.filterNot { it in requestedTasks }
        if (tasksToFilter.isEmpty()) return
        val rootBuild = buildRegistry.rootBuild
        for (taskName in tasksToFilter) {
            val filter = taskSelector.resolveExcludedTaskName(rootBuild, taskName)
            workGraph.addFilter(filter.build, filter.filter)
        }
    }
}
```

- [ ] **Step 2: Update the service registration to pass the new constructor args**

In `BuildTreeModelControllerServices.kt` around line 145, `add(BuildTreeWorkGraphPreparer::class.java, ConfigurationCacheAwareBuildTreeWorkGraphPreparer::class.java)` — verify the DI framework can resolve `StartParameterInternal` and `BuildStateRegistry`. If the service registry needs explicit wiring, update accordingly (typically Gradle's DI auto-resolves constructor params from registered services; `BuildStateRegistry` and `BuildTaskSelector` are already injected into `DefaultBuildTreeWorkGraphPreparer`, so this should just work).

- [ ] **Step 3: Verify compilation**

Run:
```bash
./gradlew :configuration-cache:compileKotlin
```
Expected: BUILD SUCCESSFUL.

- [ ] **Step 4: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheAwareBuildTreeWorkGraphPreparer.kt \
        platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/BuildTreeModelControllerServices.kt
git commit -m "$(cat <<'EOF'
feat(cc): synthesize task-graph filters on superset load

Reuses the existing -x exclusion mechanism via addFilter(), so loaded
tasks not in the current request are dropped from the scheduled plan.

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

---

## Phase 7 — Integration tests

### Task 15: Run Test 1 (the target test) and confirm it now passes

**Files:**
- Reference (no edits): `platforms/core-configuration/configuration-cache/src/integTest/groovy/org/gradle/internal/cc/impl/ConfigurationCacheIntegrationTest.groovy:287` (`"cache entry is keyed by requested task selection across three tasks"`)

- [ ] **Step 1: Run the existing target test**

```bash
./gradlew :configuration-cache:integTest --tests "org.gradle.internal.cc.impl.ConfigurationCacheIntegrationTest.cache entry is keyed by requested task selection across three tasks"
```

Expected: PASS. If failing, read `/build/test-results/integTest/*.xml` and diagnose. Common failure modes:
- The third `configurationCacheRun "a"` reports `assertStateStored` (not loaded) → the superset selection is not picking the `[a,b,c]` entry. Check that `findCompatibleEntry` is being called and the env key matches.
- `assertTasksNotScheduled(":b")` fails → the filter synthesis isn't running. Check `cache.storedRequestedTasksIfSuperset` is non-null on load.
- `result.assertTasksExecuted(":a")` fails with "task `b` is required but excluded" → the test's `b` and `c` tasks should be independent; verify the test source matches the spec's Test 1.

- [ ] **Step 2: If green, commit any incidental fixes from diagnosis**

If no incidental edits were needed, skip to the next task.

### Task 16: Test 2 — superset filter on dependent task produces existing `-x` error

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/integTest/groovy/org/gradle/internal/cc/impl/ConfigurationCacheIntegrationTest.groovy`

- [ ] **Step 1: Write the failing test**

Add a new test method to the file (after the target Test 1, around line 323):

```groovy
    def "superset load that filters a transitive dependency fails like -x"() {
        given:
        def configurationCache = newConfigurationCacheFixture()
        buildFile << """
            ['a', 'b', 'c'].each { name ->
                tasks.register(name) {
                    doLast { println name }
                }
            }
            tasks.named('a') { dependsOn 'b' }
        """

        when:
        configurationCacheRun "a", "b", "c"

        then:
        configurationCache.assertStateStored()
        result.assertTasksExecuted(":b", ":a", ":c")

        when:
        fails "a", "--configuration-cache"

        then:
        // Load was attempted as a superset (b and c synthesized as filters).
        // -x semantics reject the build because :a depends on :b.
        failure.assertHasCause("Task ':b' is excluded but is required by tasks: 'task ':a''")
    }
```

Note: the exact error message string may differ — adjust to match what Gradle actually produces today for `gradle -x b a`. Run `./gradlew foo -x bar` in a tiny project once if uncertain, OR check `BuildTaskSelector` source.

- [ ] **Step 2: Run the test**

```bash
./gradlew :configuration-cache:integTest --tests "org.gradle.internal.cc.impl.ConfigurationCacheIntegrationTest.superset load that filters a transitive dependency fails like -x"
```

Expected: PASS (the test is verifying that we DO reuse the existing `-x` error path, not bypass it).

- [ ] **Step 3: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/integTest/groovy/org/gradle/internal/cc/impl/ConfigurationCacheIntegrationTest.groovy
git commit -m "$(cat <<'EOF'
test(cc): superset load with dependent filtered task fails like -x

Verifies non-goal #2 from the spec: filtering a transitive dependency
out of the work graph produces the same error as gradle -x b a.

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

### Task 17: Test 3 — index self-heals when entry directory is gone

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/integTest/groovy/org/gradle/internal/cc/impl/ConfigurationCacheIntegrationTest.groovy`

- [ ] **Step 1: Write the failing test**

Add:

```groovy
    def "missing entry directory invalidates index row and triggers cold store"() {
        given:
        def configurationCache = newConfigurationCacheFixture()
        buildFile << """
            ['a', 'b', 'c'].each { name ->
                tasks.register(name) {
                    doLast { println name }
                }
            }
        """

        when:
        configurationCacheRun "a", "b", "c"

        then:
        configurationCache.assertStateStored()

        when:
        // Simulate external cleanup: delete every entry directory under the CC root.
        // Index files in `index/` survive.
        def ccRoot = new File(testDirectory, ".gradle/configuration-cache")
        ccRoot.eachDir { dir ->
            if (dir.name != "index") {
                dir.deleteDir()
            }
        }
        configurationCacheRun "a"

        then:
        configurationCache.assertStateStored()
    }
```

- [ ] **Step 2: Run the test**

```bash
./gradlew :configuration-cache:integTest --tests "org.gradle.internal.cc.impl.ConfigurationCacheIntegrationTest.missing entry directory invalidates index row and triggers cold store"
```

Expected: PASS. If the path `.gradle/configuration-cache` is wrong for your env, find the correct one via:

```bash
grep -rn "configuration-cache" /Users/ttresansky/Projects/gradle-worktrees/master/platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheRepository.kt
```

(Line 276: `.createCrossVersionCacheBuilder("configuration-cache")`.)

- [ ] **Step 3: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/integTest/groovy/org/gradle/internal/cc/impl/ConfigurationCacheIntegrationTest.groovy
git commit -m "$(cat <<'EOF'
test(cc): superset index self-heals missing entry directories

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

### Task 18: Test 4 — task arguments fall back to exact-match (no superset reuse)

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/integTest/groovy/org/gradle/internal/cc/impl/ConfigurationCacheIntegrationTest.groovy`

- [ ] **Step 1: Write the test**

```groovy
    def "task arguments disable superset matching"() {
        given:
        def configurationCache = newConfigurationCacheFixture()
        buildFile << """
            tasks.register('printer') {
                doLast { println 'printed' }
            }
            tasks.register('other') {
                doLast { println 'other' }
            }
        """

        when:
        // Use --rerun as an example of a per-task argument that goes into taskNames as "--rerun".
        configurationCacheRun "printer", "--rerun", "other"

        then:
        configurationCache.assertStateStored()

        when:
        configurationCacheRun "printer"

        then:
        // Args guard short-circuited superset lookup. Cold store, not superset reuse.
        configurationCache.assertStateStored()
    }
```

- [ ] **Step 2: Run**

```bash
./gradlew :configuration-cache:integTest --tests "org.gradle.internal.cc.impl.ConfigurationCacheIntegrationTest.task arguments disable superset matching"
```

Expected: PASS.

- [ ] **Step 3: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/integTest/groovy/org/gradle/internal/cc/impl/ConfigurationCacheIntegrationTest.groovy
git commit -m "$(cat <<'EOF'
test(cc): args guard prevents superset matching

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

### Task 19: Test 5 — different environment keys cannot superset-match

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/integTest/groovy/org/gradle/internal/cc/impl/ConfigurationCacheIntegrationTest.groovy`

- [ ] **Step 1: Write the test**

```groovy
    def "different environment keys cannot superset-match"() {
        given:
        def configurationCache = newConfigurationCacheFixture()
        buildFile << """
            ['a', 'b', 'c'].each { name ->
                tasks.register(name) {
                    doLast { println name }
                }
            }
        """

        when:
        configurationCacheRun "a", "b", "c", "-Dfoo=1"

        then:
        configurationCache.assertStateStored()

        when:
        configurationCacheRun "a", "-Dfoo=2"

        then:
        configurationCache.assertStateStored()
    }
```

- [ ] **Step 2: Run**

```bash
./gradlew :configuration-cache:integTest --tests "org.gradle.internal.cc.impl.ConfigurationCacheIntegrationTest.different environment keys cannot superset-match"
```

Expected: PASS. Note: system properties may or may not be part of the env key, depending on Gradle CC behavior. If `-D` is not part of the env key, swap for something that definitely is (e.g. `--offline` flag).

- [ ] **Step 3: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/integTest/groovy/org/gradle/internal/cc/impl/ConfigurationCacheIntegrationTest.groovy
git commit -m "$(cat <<'EOF'
test(cc): env key boundary prevents superset match

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

### Task 20: Test 6 — whenReady flag blocks superset; absence allows it

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/integTest/groovy/org/gradle/internal/cc/impl/ConfigurationCacheIntegrationTest.groovy`

- [ ] **Step 1: Write the negative test (6a)**

```groovy
    def "task graph access flags entry as superset-ineligible"() {
        given:
        def configurationCache = newConfigurationCacheFixture()
        buildFile << """
            ['a', 'b', 'c'].each { name ->
                tasks.register(name) {
                    doLast { println name }
                }
            }
            gradle.taskGraph.whenReady { tg ->
                println 'whenReady saw ' + tg.allTasks*.name.join(',')
            }
        """

        when:
        configurationCacheRun "a", "b", "c"

        then:
        configurationCache.assertStateStored()

        when:
        configurationCacheRun "a"

        then:
        // Flag set: superset reuse blocked. Cold store at the new key.
        configurationCache.assertStateStored()

        when:
        configurationCacheRun "a", "b", "c"

        then:
        // Exact match still works for flagged entries.
        configurationCache.assertStateLoaded()
    }
```

- [ ] **Step 2: Write the positive test (6b)**

Already covered by Test 1 — no further test needed.

- [ ] **Step 3: Run 6a**

```bash
./gradlew :configuration-cache:integTest --tests "org.gradle.internal.cc.impl.ConfigurationCacheIntegrationTest.task graph access flags entry as superset-ineligible"
```

Expected: PASS.

- [ ] **Step 4: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/integTest/groovy/org/gradle/internal/cc/impl/ConfigurationCacheIntegrationTest.groovy
git commit -m "$(cat <<'EOF'
test(cc): whenReady access disables superset reuse

Negative variant: whenReady-using build cannot serve a subset request
from a stored superset. Exact match still works for flagged entries.

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

### Task 21: Test 7 — Gradle-internal task-graph queries do NOT trigger the flag

**Files:**
- Modify: `platforms/core-configuration/configuration-cache/src/integTest/groovy/org/gradle/internal/cc/impl/ConfigurationCacheIntegrationTest.groovy`

- [ ] **Step 1: Write the test**

```groovy
    def "internal task graph queries do not disable superset reuse"() {
        // This is the same build as Test 1 (no user-code whenReady). The CC store
        // path itself calls taskGraph.hasScheduledWork() and collectScheduledWork()
        // (ConfigurationCacheState.kt:308, :504). Those must not trigger the flag.
        given:
        def configurationCache = newConfigurationCacheFixture()
        buildFile << """
            ['a', 'b', 'c'].each { name ->
                tasks.register(name) {
                    doLast { println name }
                }
            }
        """

        when:
        configurationCacheRun "a", "b", "c"

        then:
        configurationCache.assertStateStored()

        when:
        configurationCacheRun "a"

        then:
        configurationCache.assertStateLoaded()
        result.assertTasksExecuted(":a")
        result.assertTasksNotScheduled(":b")
        result.assertTasksNotScheduled(":c")
    }
```

- [ ] **Step 2: Run**

```bash
./gradlew :configuration-cache:integTest --tests "org.gradle.internal.cc.impl.ConfigurationCacheIntegrationTest.internal task graph queries do not disable superset reuse"
```

Expected: PASS. (This validates the `InternalListener`-based internal/user distinction in the wrapper.)

- [ ] **Step 3: Commit**

```bash
git add platforms/core-configuration/configuration-cache/src/integTest/groovy/org/gradle/internal/cc/impl/ConfigurationCacheIntegrationTest.groovy
git commit -m "$(cat <<'EOF'
test(cc): Gradle-internal task graph queries don't flag entries

Co-Authored-By: Claude Opus 4.7 (1M context) <noreply@anthropic.com>
EOF
)"
```

### Task 22: Run the full CC integration suite to catch regressions

- [ ] **Step 1: Run integTest**

```bash
./gradlew :configuration-cache:integTest
```

Expected: BUILD SUCCESSFUL.

- [ ] **Step 2: If failures**

Investigate failures via `platforms/core-configuration/configuration-cache/build/test-results/integTest/*.xml`. Common regressions:
- Tests asserting `assertStateStored` on second runs of identical tasks may flake if the LRU cleanup excludes the index dir incorrectly — confirm via `find <ccRoot>` that the on-disk layout is sane.
- Tests using `configurationCacheRun` with mixed `-x` and tasks may now route through superset matching unexpectedly — check the args guard.

Fix and re-run.

- [ ] **Step 3: Commit any fixes**

```bash
git add <touched files>
git commit -m "fix(cc): <description of regression fixed>"
```

---

## Final verification

- [ ] **All tests pass:** `./gradlew :configuration-cache:test :configuration-cache:integTest`
- [ ] **Spec coverage check (manual):** Open `docs/superpowers/specs/2026-05-13-cc-superset-lookup-design.md` and verify every section maps to a task above.
  - §1 (env key) → Task 1
  - §1.5 (access tracking) → Tasks 7, 8, 9
  - §2 (index file) → Tasks 3, 4
  - §3 (cleanup exclusion) → Task 6
  - §4 (find/record API) → Task 5
  - §5 (DefaultConfigurationCache wiring) → Tasks 10, 11, 12, 13
  - §6 (preparer) → Task 14
  - Tests 1–7 → Tasks 15–21

---

## Self-review notes

- **Placeholders:** none. Each step contains the actual code.
- **Type consistency:** `IndexedVariant`, `CompatibleEntry`, `SupersetIndex.selectBestMatch`, `findCompatibleEntry`/`recordEntry`, `wasTaskGraphAccessed`, `storedRequestedTasksIfSuperset`, `effectiveStoreKey` — all consistent across tasks.
- **Known soft spots in this plan**:
  - Task 8: the exact `TaskExecutionGraphInternal` method signatures may differ in subtle ways (return-type variance, default methods). The task instructs the worker to adjust if compilation fails. This is intentional — the alternative is a 100-line override list with no test coverage of the contract.
  - Task 9: the wiring point assumes `CrossBuildConfigurationReportingGradle` is the right install location for the wrapper. If `getTaskGraph()` is also resolved via other paths in store mode (e.g. directly through `GradleInternal` without this reporter), Tests 6a may pass spuriously. Mitigation: Task 20 is explicitly designed to fail loudly if the wrapper isn't installed.
  - Task 13: re-binding the store on fingerprint miss touches a `lazy { ... }` and may interact awkwardly with several call sites of `store.useForStore`. The plan provides one approach (`storeForWriting` accessor + `supersetMissFallback` flag); if this proves too entangled, an alternative is to recompute `findCompatibleEntry` to a less-aggressive choice. Re-run Task 13 verification carefully.

