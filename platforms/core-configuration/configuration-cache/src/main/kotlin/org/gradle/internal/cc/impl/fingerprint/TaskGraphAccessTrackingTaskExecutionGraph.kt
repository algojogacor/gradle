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
 * Forwards every method to [delegate] via Kotlin interface delegation.
 * Overrides only the methods that represent user-code observation of the task
 * graph (whenReady, listener registrations, hasTask/findTask/allTasks queries)
 * and notifies [onAccess] for those.
 *
 * Calls originating in Gradle internals are skipped: listener-registration
 * variants check for the [InternalListener] marker; direct queries that are
 * only called by Gradle's own code (size(), hasScheduledWork(),
 * collectScheduledWork(), populate(), execute(), resetState()) are forwarded
 * without flagging via the `by delegate` mechanism.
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
        onAccess()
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
        onAccess()
        @Suppress("DEPRECATION")
        delegate.beforeTask(closure)
    }

    @Deprecated("Deprecated in Java")
    override fun beforeTask(action: Action<Task>) {
        markIfNotInternal(action)
        @Suppress("DEPRECATION")
        delegate.beforeTask(action)
    }

    @Deprecated("Deprecated in Java")
    override fun afterTask(closure: Closure<*>) {
        onAccess()
        @Suppress("DEPRECATION")
        delegate.afterTask(closure)
    }

    @Deprecated("Deprecated in Java")
    override fun afterTask(action: Action<Task>) {
        markIfNotInternal(action)
        @Suppress("DEPRECATION")
        delegate.afterTask(action)
    }

    // === Direct user-facing queries ===

    override fun hasTask(task: Task): Boolean {
        onAccess()
        return delegate.hasTask(task)
    }

    override fun hasTask(path: String): Boolean {
        onAccess()
        return delegate.hasTask(path)
    }

    override fun findTask(path: String): Task? {
        onAccess()
        return delegate.findTask(path)
    }

    override fun getAllTasks(): MutableList<Task> {
        onAccess()
        return delegate.allTasks
    }

    override fun getFilteredTasks(): MutableSet<Task> {
        onAccess()
        return delegate.filteredTasks
    }

    override fun getDependencies(task: Task): MutableSet<Task> {
        onAccess()
        return delegate.getDependencies(task)
    }
}
