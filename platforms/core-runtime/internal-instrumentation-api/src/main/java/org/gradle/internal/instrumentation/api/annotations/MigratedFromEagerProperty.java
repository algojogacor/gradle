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

package org.gradle.internal.instrumentation.api.annotations;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Documents that the annotated property getter (typically an override of an interface getter)
 * replaces an earlier eager property, but does not itself drive any bytecode-upgrade synthesis.
 *
 * <p>The bytecode upgrade for this property is performed via {@link ReplacesEagerProperty} on
 * the supertype (interface or base class). The instrumentation processor ignores
 * {@code @MigratedFromEagerProperty} entirely; its purpose is purely informational, so a reader
 * of the override site can see the property's history without having to walk the type hierarchy.
 *
 * <p>This is a transitional marker: while the eager setter exists as a hand-written
 * source-level forwarder, the property is fully covered by source dispatch (for setters) plus
 * the supertype's bytecode upgrade (for getters). When the source-level setter is later
 * removed, this annotation should be promoted to a full {@link ReplacesEagerProperty}
 * (with appropriate {@code replacedAccessors} or {@code adapter}) so the bytecode-upgrade tool
 * starts synthesising the eager accessors at this site.
 *
 * @see ReplacesEagerProperty
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface MigratedFromEagerProperty {
}
