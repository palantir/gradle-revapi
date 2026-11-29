/*
 * (c) Copyright 2019 Palantir Technologies Inc. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.palantir.gradle.revapi;

import com.palantir.gradle.revapi.ResolveOldApi.OldApi;
import com.palantir.gradle.revapi.config.AcceptedBreak;
import com.palantir.gradle.revapi.config.GroupAndName;
import java.io.File;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.artifacts.result.ComponentResult;
import org.gradle.api.attributes.Usage;
import org.gradle.api.file.FileCollection;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.provider.Provider;
import org.gradle.api.specs.Spec;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.Jar;
import org.gradle.language.base.plugins.LifecycleBasePlugin;

public final class RevapiPlugin implements Plugin<Project> {
    public static final String VERSION_OVERRIDE_TASK_NAME = "revapiVersionOverride";
    public static final String ACCEPT_BREAK_TASK_NAME = "revapiAcceptBreak";
    public static final String ACCEPT_ALL_BREAKS_TASK_NAME = "revapiAcceptAllBreaks";

    @Override
    public void apply(Project project) {
        project.getPluginManager().apply(LifecycleBasePlugin.class);

        @SuppressWarnings("for-rollout:GradleTypesAsFields")
        RevapiExtension extension = project.getExtensions().create("revapi", RevapiExtension.class, project);

        ConfigManager configManager = new ConfigManager(configFile(project));

        project.getTasks().register(VERSION_OVERRIDE_TASK_NAME, RevapiVersionOverrideTask.class, task -> {
            task.getConfigManager().set(configManager);
        });

        project.getTasks().register(ACCEPT_BREAK_TASK_NAME, RevapiAcceptBreakTask.class, task -> {
            task.getConfigManager().set(configManager);
        });

        Provider<Optional<OldApi>> maybeOldApi = ResolveOldApi.oldApiProvider(project, extension, configManager);
        Spec<Task> oldApiIsPresent = _task -> maybeOldApi.get().isPresent();

        AtomicBoolean configured = new AtomicBoolean(false);

        project.getPluginManager().withPlugin("java", _applied -> {
            if (configured.compareAndSet(false, true)) {
                configureAnalysisTasks(
                        project,
                        extension,
                        configManager,
                        maybeOldApi,
                        oldApiIsPresent,
                        JavaPlugin.COMPILE_CLASSPATH_CONFIGURATION_NAME,
                        JavaPlugin.API_ELEMENTS_CONFIGURATION_NAME,
                        JavaPlugin.RUNTIME_ELEMENTS_CONFIGURATION_NAME);
            }
        });

        project.getPluginManager().withPlugin("com.android.library", _applied -> {
            if (configured.compareAndSet(false, true)) {
                configureAnalysisTasks(
                        project,
                        extension,
                        configManager,
                        maybeOldApi,
                        oldApiIsPresent,
                        "releaseCompileClasspath",
                        "releaseApiElements",
                        "releaseApiElements");
            }
        });

        project.afterEvaluate(p -> {
            if (!configured.get()) {
                p.getPluginManager().apply(JavaPlugin.class);
            }
        });
    }

    @SuppressWarnings({"for-rollout:TaskDependsOn", "for-rollout:deprecation"})
    private void configureAnalysisTasks(
            Project project,
            RevapiExtension extension,
            ConfigManager configManager,
            Provider<Optional<OldApi>> maybeOldApi,
            Spec<Task> oldApiIsPresent,
            String compileClasspathConfigName,
            String apiElementsConfigName,
            String outgoingElementsConfigName) {

        TaskProvider<RevapiAnalyzeTask> analyzeTask = project.getTasks()
                .register("revapiAnalyze", RevapiAnalyzeTask.class, task -> {
                    @SuppressWarnings("for-rollout:ConfigurationAvoidanceRegistration")
                    Configuration revapiNewApi = project.getConfigurations().create("revapiNewApi", conf -> {
                        conf.extendsFrom(project.getConfigurations().getByName(compileClasspathConfigName));
                        configureApiUsage(project, conf);
                        conf.setCanBeConsumed(false);
                    });

                    @SuppressWarnings("for-rollout:ConfigurationAvoidanceRegistration")
                    Configuration revapiNewApiElements = project.getConfigurations()
                            .create("revapiNewApiElements", conf -> {
                                conf.extendsFrom(project.getConfigurations().getByName(apiElementsConfigName));
                                configureApiUsage(project, conf);
                                conf.setCanBeConsumed(false);
                            });

                    task.getAcceptedBreaks().set(acceptedBreaks(project, configManager, extension.oldGroupAndName()));

                    // we don't want to just grab the output of the 'jar' task, because peiple using
                    // 'com.palantir.shadow-jar' actually publish the output of a different task: 'shadowJar'
                    FileCollection thisJarFile = project.getConfigurations()
                            .getByName(outgoingElementsConfigName)
                            .getOutgoing()
                            .getArtifacts()
                            .getFiles();

                    FileCollection otherProjectsOutputs = revapiNewApiElements
                            .getIncoming()
                            .artifactView(vc -> vc.componentFilter(ci -> ci instanceof ProjectComponentIdentifier))
                            .getFiles();

                    // Note: this should propagate the dependency on the necessary tasks to build the other projects
                    task.getNewApiJars().set(thisJarFile.plus(otherProjectsOutputs));
                    task.getNewApiDependencyJars()
                            .set(revapiNewApi.minus(task.getNewApiJars().get()));
                    task.getJarsToReportBreaks()
                            .set(project.provider(
                                    () -> thisJarFile.plus(task.getOldApiJars().get())));
                    task.getOldApiJars()
                            .set(maybeOldApi.map(oldApi ->
                                    oldApi.map(OldApi::jars).map(project::files).orElseGet(project::files)));
                    task.getOldApiDependencyJars()
                            .set(maybeOldApi.map(oldApi -> oldApi.map(OldApi::dependencyJars)
                                    .map(project::files)
                                    .orElseGet(project::files)));

                    task.getAnalysisResultsFile().set(new File(project.getBuildDir(), "revapi/revapi-results.json"));

                    task.onlyIf(oldApiIsPresent);
                });

        TaskProvider<RevapiReportTask> reportTask = project.getTasks()
                .register("revapi", RevapiReportTask.class, task -> {
                    task.dependsOn(analyzeTask);
                    task.getAnalysisResultsFile().set(analyzeTask.flatMap(RevapiAnalyzeTask::getAnalysisResultsFile));
                    task.getJunitOutputFile().set(junitOutput(project));

                    task.onlyIf(oldApiIsPresent);
                });

        project.getTasks().findByName(LifecycleBasePlugin.CHECK_TASK_NAME).dependsOn(reportTask);

        project.getTasks().register(ACCEPT_ALL_BREAKS_TASK_NAME, RevapiAcceptAllBreaksTask.class, task -> {
            task.dependsOn(analyzeTask);

            task.getOldGroupNameVersion().set(project.getProviders().provider(extension::oldGroupNameVersion));
            task.getConfigManager().set(configManager);
            task.getAnalysisResultsFile().set(analyzeTask.flatMap(RevapiAnalyzeTask::getAnalysisResultsFile));
            task.onlyIf(oldApiIsPresent);
        });
    }

    /** In order to ensure we resolve the right variants with usage {@link Usage.JAVA_API}. */
    private static void configureApiUsage(Project project, Configuration conf) {
        conf.attributes(attrs ->
                attrs.attribute(Usage.USAGE_ATTRIBUTE, project.getObjects().named(Usage.class, Usage.JAVA_API)));
    }

    private Provider<Set<AcceptedBreak>> acceptedBreaks(
            Project project, ConfigManager configManager, Provider<GroupAndName> oldGroupAndNameProvider) {

        return GradleUtils.memoisedProvider(
                project,
                () -> configManager.fromFileOrEmptyIfDoesNotExist().acceptedBreaksFor(oldGroupAndNameProvider.get()));
    }

    // visible for testing
    static Provider<Set<Jar>> allJarTasksIncludingDependencies(Project project, Configuration configuration) {
        // Provider so that we don't resolve the configuration at compile time, which is bad for gradle performance
        return GradleUtils.memoisedProvider(
                project,
                () -> configuration.getIncoming().getResolutionResult().getAllComponents().stream()
                        .map(ComponentResult::getId)
                        .filter(resolvedComponentResult ->
                                resolvedComponentResult instanceof ProjectComponentIdentifier)
                        .map(resolvedComponentResult -> (ProjectComponentIdentifier) resolvedComponentResult)
                        .map(ProjectComponentIdentifier::getProjectPath)
                        .map(project.getRootProject()::project)
                        .flatMap(dependentProject -> dependentProject
                                .getTasks()
                                .withType(Jar.class)
                                .matching(jar -> jar.getName().equals(JavaPlugin.JAR_TASK_NAME))
                                .stream())
                        .collect(Collectors.toSet()));
    }

    private static File configFile(Project project) {
        return new File(project.getRootDir(), ".palantir/revapi.yml");
    }

    private File junitOutput(Project project) {
        Optional<String> circleReportsDir = Optional.ofNullable(System.getenv("CIRCLE_TEST_REPORTS"));
        @SuppressWarnings("for-rollout:deprecation")
        File reportsDir = circleReportsDir.map(File::new).orElseGet(project::getBuildDir);
        return new File(reportsDir, "junit-reports/revapi/revapi-" + project.getName() + ".xml");
    }
}
