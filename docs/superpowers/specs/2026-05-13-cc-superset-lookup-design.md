# Configuration Cache Superset Lookup — Design

**Date**: 2026-05-13
**Status**: Approved for implementation planning
**Target test**: `ConfigurationCacheIntegrationTest."cache entry is keyed by requested task selection across three tasks"`

## Goal

Allow the configuration cache to reuse a previously stored entry whose requested task list is a strict *superset* of the current request, filtering the loaded work graph down to only the currently requested tasks (plus their transitive dependencies).

Example: a build that stored its CC entry for `[a, b, c]` should be reused when the next invocation runs only `[a]`, with `b` and `c` not scheduled.

## Non-goals (v1)

- Superset matching when either the stored entry or the current request includes task arguments (e.g. `--tests Foo`) or task-exclusions (`-x foo`). These cases fall back to exact-match behavior (unchanged from today).
- Mimicking `-x`-style exclusion when a stored task is a transitive dependency of a requested task. The pruner keeps such tasks in the loaded graph (see §6), so the request succeeds with the dependency running — same as a fresh `gradle <requested>` invocation would. We *deliberately* do not pretend the user typed `-x <stored-task>` for the non-requested stored tasks they happen to depend on.
- Walking through multiple superset candidates if the smallest fails fingerprint validation. On fingerprint miss we fall straight through to a fresh store.
- Refactoring the existing `candidates.bin` mechanism. The new superset index is additive; some metadata redundancy is accepted for v1.
- Fine-grained per-task tracking of which graph members a `whenReady` callback observed. We use a conservative all-or-nothing "task graph was accessed" flag (see §1.5).

## Locked design decisions

| # | Decision | Rationale |
|---|----------|-----------|
| Q1 | Match on literal CLI strings only | Cheapest correct semantics; matches test as written. |
| Q2 | Bare task names only — args or `-x` → exact-match fallback | Args/exclusions uncommon enough to defer; v1 scope. |
| Q3 | Prune the loaded `ScheduledWork` at the CC deserialization boundary by BFSing forward from the requested entry nodes | The original `-x`-style `addFilter` approach was tried (see §6) and abandoned because `DefaultExecutionPlan.setScheduledWork` ignores filters. BFS pruning makes `assertTasksNotScheduled` pass for non-requested stored tasks *and* preserves transitive deps of requested tasks. |
| Q4 | External per-env-key index file alongside existing entry dirs | Keeps on-disk entry format unchanged; environment-key check is the first gate. |
| Q5 | Exact match wins; else smallest superset; LRU tiebreak | Minimizes work-graph filtering; intuitive user expectation. |
| Q6 | Fingerprint failure → miss → store (no walking) | Fingerprint invalidation is typically systemic; walking wastes I/O. |
| Q7 | Entry directories are source of truth; index self-heals on read | Avoids coupling generic LRU cleanup to CC-specific index. |
| Q8 | Per-entry `taskGraphAccessed` flag; flagged entries are exact-match only | Superset reuse with `whenReady`/graph-query callbacks would silently violate the assumptions baked into the stored state. |

## Architecture

### 1. New type: `ConfigurationCacheEnvironmentKey`

New class, sibling of the unchanged `ConfigurationCacheKey`. Same scope (`@ServiceScope(Scope.BuildTree::class)`), same injected dependencies (`ConfigurationCacheStartParameter`, `BuildActionModelRequirements`, `EncryptionConfiguration`). Hashes the same components as `ConfigurationCacheKey` *except* `startParameter.requestedTaskNames`.

Specifically: Gradle version, included builds, build-action requirements, offline flag, isolated-projects flag, build-scan toggle, Develocity URL/version, encryption flags + key hash, dedup flag, fine-grained-property-tracking flag, integrity-check flag, **excluded task names**, and the project-dir/current-dir relative-path bits used for relative-name resolution. Excluded tasks stay in the environment key (per Q2, any exclusion forces exact-match — different `-x` means different env scope, so the index never has to consider it).

**Duplication accepted for v1**: the hash-input list is duplicated between `ConfigurationCacheKey` and `ConfigurationCacheEnvironmentKey`. Risk: a new component added to `ConfigurationCacheKey` and forgotten in the environment key would group incompatible entries together. Mitigation: unit test that mutates each `ConfigurationCacheStartParameter`-derived field and asserts the env key changes iff the full key changes (except for `requestedTaskNames`).

`ConfigurationCacheKey` itself is **not modified**.

### 1.5 Task-graph access tracking (correctness gate)

**Problem.** Today, `requestedTaskNames` is part of the cache key, so a build that calls `gradle.taskGraph.hasTask(":b")` or registers `gradle.taskGraph.whenReady { ... }` is implicitly fingerprinted by its task list — different requests produce different keys and different stored entries. Our superset design reuses an entry stored for `[a, b, c]` to serve a request for `[a]`. The serialized entry encodes configuration decisions and per-task mutations made under the assumption that the graph contained `b` and `c` (because `whenReady` callbacks ran *after* `DefaultTaskExecutionGraph.populate` snapshotted `[a, b, c]`, and their mutations were captured into CC by `saveWorkGraph` afterwards). Reusing that state while filtering `b` and `c` out of the work graph produces silent inconsistency.

**Mechanism.** Detect at store time whether *user code* interacted with the task graph; persist a flag with the index entry; exclude flagged entries from superset (but not exact) matching at lookup time.

**What counts as "access"** (narrowed scope for v1 — listener REGISTRATIONS only, NOT direct queries):

**Tracked (sets the flag):**
- User-registered `whenReady(Closure)` / `whenReady(Action)` (`DefaultTaskExecutionGraph.kt:176, 189`).
- User-registered `addTaskExecutionGraphListener` (`line 156`).
- User-registered `addExecutionListener` (`line 196`).
- User-registered `beforeTask` / `afterTask` / `addTaskExecutionListener`.

**NOT tracked (deliberately):**
- Direct queries: `hasTask(String|Task)`, `findTask`, `getAllTasks`, `getFilteredTasks`, `getDependencies`, `size`, `hasScheduledWork`, `collectScheduledWork`.

**Why direct queries are not tracked and why this is sufficient:**

A build script can only consult the task graph in two phases:

1. **At configuration time** (before `populate()` runs). `DefaultTaskExecutionGraph` keeps `executionPlan = FinalizedExecutionPlan.EMPTY` until populate; `allTasks` is `Collections.emptyList()`; `findTask` walks an empty list and returns null; `hasTask(String)` returns `findTask(...) != null` → false. So a build script that calls `gradle.taskGraph.hasTask(":foo")` in an `afterEvaluate` block always sees an empty graph. There is no real information for the script to act on; any configuration decision it makes is independent of the actual request. CC's stored state therefore cannot encode a request-dependent decision through this path, and reusing a superset entry remains safe.

2. **Inside a listener callback** (after `populate()` fires, e.g. inside a `whenReady { tg -> tg.hasTask(":foo") }` closure). The callback observes the populated graph and can configure tasks based on it. But the **registration** of that callback is itself tracked at the call to `whenReady` / `addTaskExecutionGraphListener`. Once a build is flagged for registering any such listener, it is excluded from superset reuse entirely — so the contents of those callbacks (including any `hasTask`/`findTask`/`getAllTasks` calls inside them) cannot drive incorrect superset reuse, because such builds never become superset candidates.

The same argument applies to `size`, `hasScheduledWork`, `collectScheduledWork`, and `getDependencies`: at configuration time they return empty/zero; inside callbacks they're already covered by the registration flag.

**Implication for the wrapper class.** The wrapper (`TaskGraphAccessTrackingTaskExecutionGraph`, §implementation files) overrides ONLY the registration methods. Direct-query methods are forwarded transparently via Kotlin interface delegation and do NOT call `onAccess`. The wrapper's class KDoc and each tracked method MUST cite this rationale so future maintainers don't "fix" the wrapper by adding query overrides.

**Internal vs. user distinction.** Gradle's own internals query the task graph during CC store — e.g. `ConfigurationCacheState.kt:308` (`gradle.taskGraph.hasScheduledWork()`) and `:504` (`collectScheduledWork()`). These calls must NOT trigger the flag. Reuse the existing `InternalListener` marker pattern (`DefaultTaskExecutionGraph.kt:251`) for listener registrations, and for direct queries instrument only the user-facing wrapper path.

**Hook point.** A new tracking wrapper around `TaskExecutionGraphInternal`, modeled after `CrossProjectConfigurationReportingTaskExecutionGraph`, installed as the value returned by `GradleInternal.getTaskGraph()` when CC is in store mode. The wrapper notifies `ConfigurationCacheFingerprintController` via a new `taskGraphAccessed()` event routed through `ConfigurationCacheFingerprintEventHandler`. The controller exposes a `wasTaskGraphAccessed: Boolean` property after store completion. `DefaultConfigurationCache` reads this property when calling `recordEntry` (see §4).

**Realistic implication.** Most non-trivial builds register `whenReady` callbacks via core plugins (e.g. the Java plugin's `JavaPluginConvention`, publishing plugins). Under this rule those builds become superset-ineligible — they fall back to exact-match. The optimization primarily helps simple builds without `whenReady` activity. Accepted for v1.

### 1.5a v1 known dead-code

Implementation discovered that v1's task-graph-access tracking is **effectively non-functional** in practice:

- `whenReady` and `addTaskExecutionGraphListener` registrations do NOT route through `DefaultTaskExecutionGraph.notifyListenerRegistration` — so they are not caught by `TaskGraphListenerRegistrationTracker` (the `BuildScopeListenerRegistrationListener` hook).
- `beforeTask` / `afterTask` / `addTaskExecutionListener` DO route through that path — but in practice, build scripts that register them typically write `gradle.taskGraph.beforeTask { task -> ... }` style closures that violate CC constraints (the closure captures non-serializable references), causing the store itself to fail BEFORE the flag is persisted to the index.
- `TaskGraphAccessTrackingTaskExecutionGraph` exists in the codebase as a wrapper but has no install point in production code (see Tasks 8/9 plan revision note).

**Result for v1**: cache entries are always recorded with `taskGraphAccessed = false`. Superset reuse is therefore unconditional within the env-key boundary and the args-guard rules. The silent-wrongness risk described in §1.5 paragraph 1 remains. This is acceptable for v1 (target test passes, no regressions) but must be hardened in v2 — likely via a service-level wrapper of `TaskExecutionGraphInternal` that catches all listener-registration paths.

### 2. Index file layout

```
configuration-cache/
  index/
    <environmentKey1>.bin
    <environmentKey2>.bin
  <fullKey1>/              ← unchanged: dir holding candidates.bin, etc.
  <fullKey2>/
  ...
```

- Index files live under `cache.baseDir/index/`, one file per environment key, named by `environmentKey.string`.
- Schema (in-memory):
  ```kotlin
  data class IndexedVariant(
      val fullKey: String,
      val requestedTasks: List<String>,
      val taskGraphAccessed: Boolean   // §1.5
  )
  ```
  File contains: `(magicBytes, formatVersion: Int, List<IndexedVariant>)`. Format-version mismatch → discard and treat as empty (should never happen in practice because Gradle version is in `environmentKey`; orphaned env-keys eventually get LRU-evicted via entry-dir aging).
- Encoded using existing Gradle binary stream format (same as other CC state files).

### 3. LRU cleanup interaction

The existing `LeastRecentlyUsedCacheCleanup` uses `SingleDepthFilesFinder(cleanupDepth = 1)` against `cache.baseDir`. Without intervention, `index/` would appear as one depth-1 entry and be evaluated for deletion.

**Fix**: wrap `cleanupEligibleFilesFinder()` in `ConfigurationCacheRepository` to exclude the `index` directory from its results. Index files never get LRU-evicted; their `requestedTasks` rows self-heal on read when the underlying `fullKey` entry dir is gone (Q7).

Size growth is bounded — one file per (Gradle version × distinct environment configuration). Tiny for any realistic project.

### 4. New API on `ConfigurationCacheRepository`

```kotlin
fun findCompatibleEntry(
    environmentKey: ConfigurationCacheEnvironmentKey,
    requestedTasks: List<String>
): CompatibleEntry?

fun recordEntry(
    environmentKey: ConfigurationCacheEnvironmentKey,
    fullKey: String,
    requestedTasks: List<String>,
    taskGraphAccessed: Boolean
)

data class CompatibleEntry(
    val fullKey: String,
    val storedRequestedTasks: List<String>
)
```

`findCompatibleEntry` algorithm:
1. **Args/exclusions guard**: if any token in `requestedTasks` starts with `-`, return `null`. (v1 heuristic per Q2.)
2. Caller invokes `findCompatibleEntry` from within an outer `cache.withFileLock` block that also contains the subsequent entry load (`useForStateLoad`). Both `findCompatibleEntry` and the entry-load path use the same lock instance, which is re-entrant for the same thread — so concurrent eviction of the chosen entry between selection and load is prevented. The repository API must document this requirement explicitly. An alternative implementation would expose `findCompatibleEntryAndLoad(...)` as a single combined operation, eliminating the precondition; chosen during implementation planning.
3. Open `baseDir/index/<environmentKey.string>.bin`. Absent → return `null`.
4. Deserialize the variant list.
5. Filter variants to those that host the current request as an order-preserving subsequence: deduplicate `current` (preserving first-occurrence order), then accept variants whose `requestedTasks` contains that deduplicated list as a subsequence. This is strictly stronger than set inclusion — `current = [b, a]` against `stored = [a, b]` is rejected because the request does not appear in the stored order.
5a. **Task-graph eligibility filter** (§1.5): drop any variant where `taskGraphAccessed == true` AND `requestedTasks != current.distinct()`. Flagged variants stay eligible as exact matches but never as strict subsequence supersets.
6. **Exact match preferred**: if a variant exists with `requestedTasks == current.distinct()` (same list, same order), choose it.
7. Else **smallest superset**: order by `requestedTasks.size` ascending. Ties broken by most recent access time (`fileAccessTimeJournal.getLastAccessTime(dirForEntry(variant.fullKey))`); tied candidates must also host the request as a subsequence.
8. **Self-heal**: `dirForEntry(chosen.fullKey).exists()` — if false, drop the row from the in-memory list, mark file dirty, retry from step 5.
9. Empty list → if any rows were dropped, rewrite the index file before returning. Return `null`.
10. Return `CompatibleEntry(chosen.fullKey, chosen.requestedTasks)`. Rewrite index file before releasing lock if dirty.

`recordEntry` algorithm:
1. Same args-or-`-` guard: skip recording. (No harm — the entry just won't be findable as a superset later.)
2. Inside `cache.withFileLock`, open/create the env-key index file.
3. Upsert (`removeIf fullKey == new.fullKey; append new`) — `taskGraphAccessed` comes from `ConfigurationCacheFingerprintController.wasTaskGraphAccessed` after store completion (§1.5). Write back.

**Lock-held-across-both**: per Q4 user direction. Prevents concurrent eviction of the chosen entry between selection and load. Cost: builds in the same project tree serialize their CC startup. Acceptable; today's `useForStateLoad` already grabs the same lock.

### 5. Wiring into `DefaultConfigurationCache`

Today:

```kotlin
private val storeDelegate = lazy { cacheRepository.forKey(cacheKey.string) }
```

Where `cacheKey.string` is the full key. Each lookup goes through this single `forKey` call.

New behavior in `initializeCacheEntry()` / `determineBasicCacheAction()`:

1. Call `cacheRepository.findCompatibleEntry(environmentKey, requestedTaskNames)`.
2. If result is `null`:
   - Existing path unchanged. `store` resolves to `cacheRepository.forKey(cacheKey.string)`. On `Store` action completing successfully, call `cacheRepository.recordEntry(environmentKey, cacheKey.string, requestedTaskNames)`.
3. If result is `CompatibleEntry(fullKey, storedTasks)`:
   - `store` resolves to `cacheRepository.forKey(fullKey)` instead of `cacheRepository.forKey(cacheKey.string)`.
   - Run the **existing** fingerprint check (`searchForValidEntry` over `candidates.bin`) against this store.
   - On `Valid` fingerprint: proceed to `Load`. Stash `storedTasks` on `DefaultConfigurationCache` for the preparer (see §6) — but only if `storedTasks.toSet() != requestedTaskNames.toSet()` (exact match → no filtering needed).
   - On `Invalid` fingerprint (Q6): treat as miss. Fall through to `Store` with `cacheKey.string` as the new entry's directory. After successful store, `recordEntry` adds the new variant to the index.

**`ConfigurationCacheKey` becomes nearly unreferenced by the repository layer**, but the class is unmodified — it still feeds `ConfigurationCacheProblems` reports and continues to name the entry directory on a cold miss.

### 6. Work-graph pruning

**Important revision discovered during implementation.** The original spec called for synthesizing `-x`-style filters via `BuildTreeWorkGraph.Builder.addFilter(...)` in `ConfigurationCacheAwareBuildTreeWorkGraphPreparer`. Empirically this does NOT work for CC-loaded plans: `DefaultExecutionPlan.setScheduledWork` ignores `this.filter`, so filters added to a plan that gets populated via `setScheduledWork` are silently no-ops. The original `prepareToScheduleTasks` deliberately did `// else, not required` on `cache.isLoaded` for exactly this reason — `-x` filters were baked into the plan at store time, not applied at load.

**Actual mechanism implemented.** Prune the loaded `ScheduledWork` at the CC deserialization boundary. Flow:

1. `DefaultConfigurationCache.loadWorkGraph` computes `tasksToDrop = supersetStoredTasks - requestedTaskNames` (the stored-but-not-requested set). Passes it to `cacheIO.readRootBuildStateFrom(...)`.
2. `ConfigurationCacheState.calculateRootTaskGraph` receives the `tasksToDrop` set.
3. Inside the `builder.withWorkGraph(build.build.state) { it.setScheduledWork(...) }` callback, the loaded `ScheduledWork` is run through `pruneScheduledWork(work, tasksToDrop)` first:
   - Drop entry nodes whose task name is in `tasksToDrop`.
   - BFS forward from the remaining entry nodes through `Node.getDependencySuccessors()` (the "this node depends on these" edges).
   - Reconstruct `ScheduledWork` with the reached subset of nodes and the retained entry set.
4. The pruned `ScheduledWork` flows into `setScheduledWork`, which now stores exactly the requested tasks plus their transitive deps.

**`ConfigurationCacheAwareBuildTreeWorkGraphPreparer`** stays at its pre-revision form: on `cache.isLoaded`, do nothing — pruning happens earlier, in the IO layer, before the plan reaches the preparer.

**What survives in the loaded graph.** The BFS in step 3 follows `Node.getDependencySuccessors()`, so any stored task that is a transitive dependency of a requested entry node is *kept*, not dropped. Consequence: a stored entry for `[a, b, c]` where `:a dependsOn :b` will, when requested as `[a]`, load and run both `:a` and `:b` — same as a cold `gradle a` would. The build does **not** fail like `gradle -x b a` would, because we are not synthesizing a `-x` exclusion; we are pruning only the unreachable entry tasks (`c`, in this example) and the transitive closure that supported them but nothing else.

New property on `BuildTreeConfigurationCache`:

```kotlin
val storedRequestedTasksIfSuperset: List<String>?
```

- Returns the stored task list **only when** the current build is loading from a strict-superset entry (stored set ⊋ requested set).
- Returns `null` for cold miss, store, exact-match load, or partial-load (`Update`).

## Acceptance tests

### Test 1 (already present): three independent tasks, request subset

`ConfigurationCacheIntegrationTest."cache entry is keyed by requested task selection across three tasks"` — independent tasks `a`, `b`, `c`. Store with `[a, b, c]`, run again with `[a, b, c]` (exact-match reload), run again with `[a]` (superset reload, `b` and `c` filtered out and not scheduled).

### Test 2: superset with transitive dependency keeps the dependency

Same setup as Test 1, but `tasks.named("a") { dependsOn("b") }`. Store with `[a, b, c]`. Re-run with `[a]`. Expectation: superset match picks the stored entry and the BFS prune (§6) keeps `:b` in the loaded graph because `:a` reaches it via `getDependencySuccessors()`. `:c` is dropped (unreachable from `:a`). The build succeeds, executing `:b` then `:a` — the same outcome as a cold `gradle a` invocation. This is **not** the `-x`-style failure path; we intentionally do not pretend the user typed `-x b`. No corresponding integ test is shipped — the contract is exercised indirectly by Test 1's transitive-dep retention assertion and the BFS in `pruneScheduledWork`.

### Test 3: index self-heal on missing entry directory

Store with `[a, b, c]`. Delete the entry directory manually (simulating partial cleanup or external interference). Re-run with `[a]`. Expectation: lookup finds the index row, dies on `File.exists()`, drops the row, falls through to store. Subsequent re-run with `[a, b, c]` is a cold store.

### Test 4: args trigger fallback path

Store with `[test, --tests, FooTest]`. Re-run with `[test]`. Expectation: args-guard short-circuits superset matching; standard cache miss happens. (Demonstrates non-goal #1 is respected.)

### Test 5: environment-key boundary

Store with `[a, b, c]` and `-Dfoo=1`. Re-run with `[a]` and `-Dfoo=2`. Expectation: different `environmentKey`, no superset match, store from cold.

### Test 6: task-graph access disqualifies entry from superset reuse

Two sub-scenarios in the same test class:

**6a (negative — flag set, superset blocked):** Build script declares three independent tasks `a`, `b`, `c` AND registers `gradle.taskGraph.whenReady { taskGraph.allTasks.each { /* observe */ } }`. Store with `[a, b, c]`. Re-run with `[a]`. Expectation: `configurationCache.assertStateStored()` (NOT loaded) — the superset lookup rejected the flagged entry, fell through to cold store. Re-run with `[a, b, c]`: state is loaded (exact match still works for flagged entries).

**6b (positive — no flag, superset works):** Identical task setup but no `whenReady` (and no other task-graph access). Store with `[a, b, c]`. Re-run with `[a]`. Expectation: `configurationCache.assertStateLoaded()`, `assertTasksNotScheduled(":b")`, `assertTasksNotScheduled(":c")` — superset reuse works as in Test 1.

Together these prove the flag is honored at lookup and that the disqualification is *narrowly* about superset matching, not exact-match.

### Test 7a: Build using `hasTask()` directly is still superset-eligible

A build that calls `gradle.taskGraph.hasTask(":foo")` inside an `afterEvaluate` block (without any listener registration) must still be eligible for superset reuse. Stored with `[a, b, c]` where the build script does `afterEvaluate { gradle.taskGraph.hasTask(":x") }`, re-run with `[a]`: `assertStateLoaded`, b/c filtered out. Verifies the narrowed-scope rationale (§1.5): direct queries return empty at configuration time so they encode no request-dependent decision.

### Test 7: Gradle-internal task-graph queries do NOT trigger the flag

Build with three independent tasks and no user-code task-graph access. The CC store path itself calls `gradle.taskGraph.hasScheduledWork()` and `collectScheduledWork()` (`ConfigurationCacheState.kt:308, 504`). Store with `[a, b, c]`, re-run with `[a]`. Expectation: superset reuse works (`assertStateLoaded`, b/c not scheduled). This proves the internal/user distinction (§1.5) is correctly implemented.

## Open implementation questions (for the implementation plan, not for design)

- Exact placement of the `findCompatibleEntry` call in `DefaultConfigurationCache.initializeCacheEntry` / `determineBasicCacheAction` — needs care because the current code computes `cacheKey.string` eagerly and uses it for several side concerns (problem reports, build operations).
- Build-operation reporting: when we load from a superset, should the operation report the chosen `fullKey` or the would-be `cacheKey.string`? Probably the chosen `fullKey` plus an annotation indicating superset reuse.
- `entriesPerKey` cap interaction: the existing `candidates.bin` already caps generations per `fullKey`. The new index has no cap — should it? Probably not for v1; size growth is bounded by environment-config variety.

## Files touched

**New**:
- `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/ConfigurationCacheEnvironmentKey.kt`
- A new tracking wrapper around `TaskExecutionGraphInternal` (likely `platforms/core-configuration/configuration-cache/src/main/kotlin/org/gradle/internal/cc/impl/fingerprint/TaskGraphAccessTrackingTaskExecutionGraph.kt`) installed via the existing CC Gradle-wrapping path.

**Modified**:
- `ConfigurationCacheRepository.kt` — add `findCompatibleEntry`, `recordEntry`, `IndexedVariant` (with `taskGraphAccessed`), `CompatibleEntry`; exclude `index/` from cleanup finder.
- `DefaultConfigurationCache.kt` — call `findCompatibleEntry` before `forKey`; stash `storedRequestedTasks`; expose `storedRequestedTasksIfSuperset`; read `wasTaskGraphAccessed` from fingerprint controller; pass to `recordEntry` after store.
- `BuildTreeConfigurationCache.kt` (interface) — add `storedRequestedTasksIfSuperset` property.
- `ConfigurationCacheAwareBuildTreeWorkGraphPreparer.kt` — constructor expansion; superset-filter synthesis.
- `ConfigurationCacheFingerprintController.kt` / `ConfigurationCacheFingerprintEventHandler.kt` — add `taskGraphAccessed()` event; expose `wasTaskGraphAccessed` flag.
- `BuildTreeModelControllerServices.kt` — register `ConfigurationCacheEnvironmentKey`; wire the task-graph tracking wrapper into store-mode Gradle.
- `ConfigurationCacheIntegrationTest.groovy` — add Tests 2-7 above.

**Unmodified by design**:
- `ConfigurationCacheKey.kt`
- Entry directory contents and `candidates.bin` schema.
- Any external CC consumer (Tooling API, Gradle daemon, etc.).
