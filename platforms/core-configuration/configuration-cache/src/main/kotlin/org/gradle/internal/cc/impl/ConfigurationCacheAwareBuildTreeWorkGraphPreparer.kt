/*
 * Copyright 2022 the original author or authors.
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

import org.gradle.execution.selection.BuildTaskSelector
import org.gradle.internal.build.BuildStateRegistry
import org.gradle.internal.buildtree.BuildTreeWorkGraph
import org.gradle.internal.buildtree.BuildTreeWorkGraphPreparer
import org.gradle.internal.buildtree.DefaultBuildTreeWorkGraphPreparer


class ConfigurationCacheAwareBuildTreeWorkGraphPreparer(
    private val buildRegistry: BuildStateRegistry,
    private val taskSelector: BuildTaskSelector,
    private val cache: BuildTreeConfigurationCache
) : BuildTreeWorkGraphPreparer {

    private val delegate = DefaultBuildTreeWorkGraphPreparer(buildRegistry, taskSelector)

    override fun prepareToScheduleTasks(workGraph: BuildTreeWorkGraph.Builder) {
        if (!cache.isLoaded) {
            delegate.prepareToScheduleTasks(workGraph)
            return
        }
        val storedTasks = cache.storedRequestedTasksIfSuperset ?: return
        val rootBuild = buildRegistry.rootBuild
        val requestedTasks = rootBuild.mutableModel.startParameter.taskNames.toSet()
        val tasksToFilter = storedTasks.filterNot { it in requestedTasks }
        if (tasksToFilter.isEmpty()) return
        for (taskName in tasksToFilter) {
            val filter = taskSelector.resolveExcludedTaskName(rootBuild, taskName)
            workGraph.addFilter(filter.build, filter.filter)
        }
    }
}
