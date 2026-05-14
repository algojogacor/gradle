/*
 * Copyright 2023 the original author or authors.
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

package org.gradle.internal.file;

import com.google.common.collect.ImmutableList;
import org.apache.tools.ant.DirectoryScanner;
import org.gradle.BuildAdapter;
import org.gradle.api.initialization.Settings;
import org.gradle.initialization.RootBuildLifecycleListener;
import org.gradle.internal.deprecation.DeprecationLogger;
import org.gradle.internal.event.AnonymousListenerBroadcast;
import org.gradle.internal.event.ListenerManager;
import org.gradle.internal.file.excludes.FileSystemDefaultExcludesListener;
import org.gradle.internal.file.excludes.GradleDefaultExcludes;

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public class DefaultFileSystemDefaultExcludesProvider implements FileSystemDefaultExcludesProvider {

    private ImmutableList<String> currentDefaultExcludes = ImmutableList.copyOf(GradleDefaultExcludes.DEFAULT_EXCLUDES);

    /**
     * The DirectoryScanner state we last observed or wrote ourselves. Used to detect user-side
     * mutations to {@link DirectoryScanner} (the deprecated legacy path) without false-positives
     * from the mirror writes this class performs in {@link #syncDirectoryScanner(Set)}.
     */
    private Set<String> lastObservedDirectoryScannerState = new HashSet<>(GradleDefaultExcludes.DEFAULT_EXCLUDES);

    private final AnonymousListenerBroadcast<FileSystemDefaultExcludesListener> broadcast;

    public DefaultFileSystemDefaultExcludesProvider(ListenerManager listenerManager) {
        broadcast = listenerManager.createAnonymousBroadcaster(FileSystemDefaultExcludesListener.class);

        listenerManager.addListener(new RootBuildLifecycleListener() {
            @Override
            public void afterStart() {
                DirectoryScanner.resetDefaultExcludes();
                currentDefaultExcludes = ImmutableList.copyOf(GradleDefaultExcludes.DEFAULT_EXCLUDES);
                lastObservedDirectoryScannerState = new HashSet<>(GradleDefaultExcludes.DEFAULT_EXCLUDES);
                broadcast.getSource().onDefaultExcludesChanged(currentDefaultExcludes);
            }
        });

        listenerManager.addListener(new BuildAdapter() {

            @Override
            public void settingsEvaluated(Settings settings) {
                Set<String> baseline = new HashSet<>(GradleDefaultExcludes.DEFAULT_EXCLUDES);
                Set<String> fromSettings = settings.getFileSystemDefaultExcludes().get();
                Set<String> fromAnt = new HashSet<>(Arrays.asList(DirectoryScanner.getDefaultExcludes()));

                boolean settingsCustomized = !fromSettings.equals(baseline);
                // Compare against what we last wrote/observed, not against the original baseline:
                // otherwise our own mirror writes from a previous settings.gradle would look like
                // user-side Ant mutations and trigger false-positive deprecations.
                boolean antMutatedByUser = !fromAnt.equals(lastObservedDirectoryScannerState);

                Set<String> resolved;
                if (settingsCustomized) {
                    if (antMutatedByUser) {
                        warnAntMutationIgnored();
                    }
                    resolved = new LinkedHashSet<>(fromSettings);
                    // PatternSpecFactory still reads DirectoryScanner directly; mirror our resolved value
                    // there so its diff check stays consistent. This will go away when PatternSpecFactory
                    // is refactored to read from the listener only.
                    syncDirectoryScanner(resolved);
                } else if (antMutatedByUser) {
                    warnAntMutationDeprecated();
                    resolved = fromAnt;
                } else {
                    resolved = baseline;
                }

                lastObservedDirectoryScannerState = new HashSet<>(Arrays.asList(DirectoryScanner.getDefaultExcludes()));
                currentDefaultExcludes = ImmutableList.copyOf(resolved);
                broadcast.getSource().onDefaultExcludesChanged(currentDefaultExcludes);
            }
        });
    }

    @Override
    public List<String> getCurrentDefaultExcludes() {
        return currentDefaultExcludes;
    }

    @Override
    public void updateCurrentDefaultExcludes(Set<String> excludes) {
        syncDirectoryScanner(excludes);

        lastObservedDirectoryScannerState = new HashSet<>(excludes);
        currentDefaultExcludes = ImmutableList.copyOf(excludes);
        broadcast.getSource().onDefaultExcludesChanged(currentDefaultExcludes);
    }

    private static void syncDirectoryScanner(Set<String> excludes) {
        for (String oldExclude : DirectoryScanner.getDefaultExcludes()) {
            if (!excludes.contains(oldExclude)) {
                DirectoryScanner.removeDefaultExclude(oldExclude);
            }
        }
        for (String exclude : excludes) {
            DirectoryScanner.addDefaultExclude(exclude);
        }
    }

    private static void warnAntMutationDeprecated() {
        DeprecationLogger.deprecateAction("Mutating org.apache.tools.ant.DirectoryScanner default excludes")
            .withAdvice("Use settings.fileSystemDefaultExcludes in settings.gradle(.kts) instead. " +
                "For example: fileSystemDefaultExcludes.add(\"**/node_modules\").")
            .willBeRemovedInGradle10()
            .withUpgradeGuideSection(9, "directoryscanner_default_excludes_deprecation")
            .nagUser();
    }

    private static void warnAntMutationIgnored() {
        DeprecationLogger.deprecateAction("Configuring file-system default excludes via both " +
                "org.apache.tools.ant.DirectoryScanner and settings.fileSystemDefaultExcludes")
            .withAdvice("settings.fileSystemDefaultExcludes takes precedence; the DirectoryScanner mutation is ignored. " +
                "Remove the DirectoryScanner calls from your settings script.")
            .willBeRemovedInGradle10()
            .withUpgradeGuideSection(9, "directoryscanner_default_excludes_deprecation")
            .nagUser();
    }
}
