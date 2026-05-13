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

import org.gradle.api.internal.BuildScopeListenerRegistrationListener
import org.gradle.internal.concurrent.Stoppable
import org.gradle.internal.event.ListenerManager
import org.gradle.internal.service.scopes.Scope
import org.gradle.internal.service.scopes.ServiceScope


/**
 * Catches user-code task-execution-graph listener registrations (beforeTask,
 * afterTask, addTaskExecutionListener) and flags the build's
 * [ConfigurationCacheFingerprintController] as having observed the task graph,
 * making the resulting cache entry ineligible for Configuration Cache superset reuse.
 *
 * Hooks into the existing [BuildScopeListenerRegistrationListener] broadcast
 * which fires from `DefaultTaskExecutionGraph.notifyListenerRegistration`.
 *
 * ## v1 gap
 *
 * `whenReady` and `addTaskExecutionGraphListener` in `DefaultTaskExecutionGraph`
 * deliberately do NOT call `notifyListenerRegistration`, so their registrations
 * are NOT caught by this listener. A build that registers only those listeners
 * will remain superset-eligible even though it observes the task graph. This is
 * the principal known-correctness gap for v1; see spec §1.5.
 *
 * Spec §1.5.
 */
@ServiceScope(Scope.Build::class)
internal
class TaskGraphListenerRegistrationTracker(
    private val controller: ConfigurationCacheFingerprintController,
    private val listenerManager: ListenerManager
) : BuildScopeListenerRegistrationListener, Stoppable {

    init {
        listenerManager.addListener(this)
    }

    override fun onBuildScopeListenerRegistration(
        listener: Any,
        invocationDescription: String,
        invocationSource: Any
    ) {
        // Any user-code listener registration on the task graph implies the build
        // is making graph-dependent decisions. Note: the BuildScopeListenerRegistrationListener
        // event is only fired from notifyListenerRegistration, which skips
        // [org.gradle.internal.InternalListener]-marked listeners — so internal Gradle
        // listeners (including CC's own) never trip this path.
        controller.taskGraphAccessed()
    }

    override fun stop() {
        listenerManager.removeListener(this)
    }
}
