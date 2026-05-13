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


/**
 * CLI option names whose values are intended to be applied at task execution time only.
 *
 * Such options are excluded from the configuration cache key so two invocations differing
 * only in these option values can share a CC entry. After a CC hit, the current invocation's
 * value is re-applied to the deserialized task.
 */
internal
object ExecutionTimeOnlyOptions {

    /** Bare option names (no `--` prefix), matching `OptionDescriptor.getName()`. */
    val NAMES: Set<String> = setOf("tests")

    private
    val FLAG_TOKENS: Set<String> = NAMES.mapTo(HashSet()) { "--$it" }

    /**
     * Returns [args] without any tokens belonging to [NAMES].
     * Handles both `--name value` and `--name=value` shapes.
     */
    fun stripFrom(args: List<String>): List<String> {
        val result = ArrayList<String>(args.size)
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            when {
                arg in FLAG_TOKENS -> i += 2 // skip "--name" and its following value
                isKeyValueToken(arg) -> i += 1 // skip "--name=value"
                else -> {
                    result.add(arg)
                    i += 1
                }
            }
        }
        return result
    }

    /**
     * Returns only the tokens in [args] that belong to [NAMES].
     * Preserves both `--name value` pairs and `--name=value` shapes.
     */
    fun extractFrom(args: List<String>): List<String> {
        val result = ArrayList<String>()
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            when {
                arg in FLAG_TOKENS -> {
                    result.add(arg)
                    if (i + 1 < args.size) {
                        result.add(args[i + 1])
                        i += 2
                    } else {
                        i += 1
                    }
                }
                isKeyValueToken(arg) -> {
                    result.add(arg)
                    i += 1
                }
                else -> i += 1
            }
        }
        return result
    }

    private
    fun isKeyValueToken(arg: String): Boolean =
        FLAG_TOKENS.any { arg.startsWith("$it=") }
}
