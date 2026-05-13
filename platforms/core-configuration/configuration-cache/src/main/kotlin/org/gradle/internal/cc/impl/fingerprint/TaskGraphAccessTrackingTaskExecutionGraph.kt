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

package org.gradle.internal.cc.impl.fingerprint

import groovy.lang.Closure
import org.gradle.api.Action
import org.gradle.api.Task
import org.gradle.api.execution.TaskExecutionGraph
import org.gradle.api.execution.TaskExecutionGraphListener
import org.gradle.execution.taskgraph.TaskExecutionGraphExecutionListener
import org.gradle.execution.taskgraph.TaskExecutionGraphInternal
import org.gradle.internal.InternalListener


/**
 * Forwards every method to [delegate] via Kotlin interface delegation. Overrides
 * ONLY the listener-registration methods (whenReady, addTaskExecutionGraphListener,
 * addExecutionListener, addTaskExecutionListener, beforeTask, afterTask). When any
 * such registration is made by user code (non-[InternalListener]), invokes [onAccess]
 * to flag this build as ineligible for Configuration Cache superset reuse.
 *
 * ## What is NOT tracked, and why this is sufficient
 *
 * Direct queries — `hasTask`, `findTask`, `getAllTasks`, `getFilteredTasks`,
 * `getDependencies`, `size`, `hasScheduledWork`, `collectScheduledWork` — are
 * deliberately NOT overridden. Justification:
 *
 *  1. **At configuration time** (before [org.gradle.execution.taskgraph.TaskExecutionGraphInternal.populate]
 *     runs), `DefaultTaskExecutionGraph` keeps its execution plan empty. `allTasks`
 *     is `emptyList()`, `findTask` returns null, `hasTask(String)` returns false.
 *     A build script that calls `gradle.taskGraph.hasTask(":foo")` in an
 *     `afterEvaluate { ... }` block sees an empty graph and cannot encode any
 *     request-dependent decision through this path.
 *
 *  2. **Inside a listener callback** (after `populate()` fires), these queries
 *     return real data — but the *registration* of that callback is already
 *     tracked here when the user code called `whenReady` / `addTaskExecutionGraphListener`
 *     / etc. Once flagged, the build is excluded from superset reuse, so the
 *     callback body's queries cannot drive incorrect reuse.
 *
 * **DO NOT** "fix" this by adding query overrides — that would falsely flag every
 * build whose plugins read the graph for benign reasons (e.g. logging), making
 * superset reuse useless in practice. The trade-off is intentional.
 *
 * Spec §1.5.
 */
internal
class TaskGraphAccessTrackingTaskExecutionGraph(
    private val delegate: TaskExecutionGraphInternal,
    private val onAccess: () -> Unit
) : TaskExecutionGraphInternal by delegate {

    private fun markIfNotInternal(listener: Any) {
        if (listener !is InternalListener) onAccess()
    }

    // === Listener registrations ===

    override fun whenReady(closure: Closure<*>) {
        // Closures cannot carry the InternalListener marker; assume user code.
        onAccess()
        delegate.whenReady(closure)
    }

    override fun whenReady(action: Action<TaskExecutionGraph>) {
        // Action variants can be InternalListener — skip those.
        markIfNotInternal(action)
        delegate.whenReady(action)
    }

    override fun addTaskExecutionGraphListener(listener: TaskExecutionGraphListener) {
        markIfNotInternal(listener)
        delegate.addTaskExecutionGraphListener(listener)
    }

    override fun addExecutionListener(listener: TaskExecutionGraphExecutionListener) {
        markIfNotInternal(listener)
        delegate.addExecutionListener(listener)
    }

    @Deprecated("Deprecated in Java")
    override fun addTaskExecutionListener(@Suppress("DEPRECATION") listener: org.gradle.api.execution.TaskExecutionListener) {
        markIfNotInternal(listener)
        @Suppress("DEPRECATION")
        delegate.addTaskExecutionListener(listener)
    }

    @Deprecated("Deprecated in Java")
    override fun beforeTask(closure: Closure<*>) {
        // Closures cannot carry the InternalListener marker; assume user code.
        onAccess()
        @Suppress("DEPRECATION")
        delegate.beforeTask(closure)
    }

    @Deprecated("Deprecated in Java")
    override fun beforeTask(action: Action<Task>) {
        // Action variants can be InternalListener — skip those.
        markIfNotInternal(action)
        @Suppress("DEPRECATION")
        delegate.beforeTask(action)
    }

    @Deprecated("Deprecated in Java")
    override fun afterTask(closure: Closure<*>) {
        // Closures cannot carry the InternalListener marker; assume user code.
        onAccess()
        @Suppress("DEPRECATION")
        delegate.afterTask(closure)
    }

    @Deprecated("Deprecated in Java")
    override fun afterTask(action: Action<Task>) {
        // Action variants can be InternalListener — skip those.
        markIfNotInternal(action)
        @Suppress("DEPRECATION")
        delegate.afterTask(action)
    }
}
