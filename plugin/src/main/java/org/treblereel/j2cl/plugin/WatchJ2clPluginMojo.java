package org.treblereel.j2cl.plugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.plugin.MavenPluginManager;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.PluginConfigurationException;
import org.apache.maven.plugin.PluginContainerException;
import org.apache.maven.plugin.PluginParameterExpressionEvaluator;
import org.apache.maven.plugin.descriptor.MojoDescriptor;
import org.apache.maven.plugins.annotations.Component;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.configuration.PlexusConfiguration;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.treblereel.j2cl.plugin.config.BuildConfig;
import org.treblereel.j2cl.plugin.context.ArtifactResolver;
import org.treblereel.j2cl.plugin.context.BuildContext;
import org.treblereel.j2cl.plugin.context.ReactorCacheInvalidation;
import org.treblereel.j2cl.plugin.context.WatchArtifactFiles;
import org.treblereel.j2cl.plugin.log.BuildLog;
import org.treblereel.j2cl.plugin.log.MavenBuildLog;
import org.treblereel.j2cl.plugin.model.Dependency;
import org.treblereel.j2cl.plugin.model.ReactorDependency;
import org.treblereel.j2cl.plugin.task.BundleJarTask;
import org.treblereel.j2cl.plugin.task.FinalTask;
import org.treblereel.j2cl.plugin.task.TaskInput;
import org.treblereel.j2cl.plugin.task.WasmFinalTask;
import org.treblereel.j2cl.plugin.tools.JavacInternals;
import org.treblereel.j2cl.plugin.xbt.XtbResolver;

import static java.nio.file.StandardWatchEventKinds.ENTRY_CREATE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_DELETE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY;
import static java.nio.file.StandardWatchEventKinds.OVERFLOW;

/**
 * Compiles the J2CL applications of the reactor and recompiles them when their sources, or the sources of their
 * reactor dependencies, change.
 * <p>
 * The goal is an aggregator: started from the root of a multi-module build it runs once and watches every
 * non-POM module that declares this plugin in its build plugins. Each application is configured as if the goal
 * had been started in its own module, so its plugin and {@code default-cli} execution configuration apply.
 */
@Mojo(
        name = "watch",
        aggregator = true,
        // Collect only: resolving would need a jar for every reactor module, which watch compiles from sources.
        requiresDependencyCollection = ResolutionScope.COMPILE_PLUS_RUNTIME
)
public class WatchJ2clPluginMojo extends AbstractJ2clPluginMojo {

    /** An application being watched, with the build context its rebuilds run in. */
    record WatchTarget(ReactorDependency root, BuildContext context) {
        String name() {
            return root.getMavenProject().getArtifactId();
        }
    }

    @Component
    private MavenPluginManager mavenPluginManager;

    @Parameter(property = "j2cl.watch.compilationLevel")
    protected String watchCompilationLevel;

    @Parameter(defaultValue = "true", property = "j2cl.watch.enableSourcemaps")
    protected boolean watchEnableSourcemaps;

    @Override
    protected void process(ReactorDependency project, BuildContext buildContext, BuildLog buildLog) {
        throw new UnsupportedOperationException("WatchJ2clPluginMojo uses its own execute() flow");
    }

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        BuildLog buildLog = new MavenBuildLog(this);
        String pluginKey = mojoExecution.getGroupId() + ":" + mojoExecution.getArtifactId();
        List<MavenProject> applications = selectWatchApplications(session.getProjects(), pluginKey);
        if (applications.size() > 1) {
            buildLog.info("Watching " + applications.size() + " applications: "
                    + applications.stream().map(MavenProject::getArtifactId).toList());
        }

        Set<String> unbuilt = WatchArtifactFiles.resolve(
                session.getProjects(), session.getAllProjects(), repoSystem, repoSession);
        if (!unbuilt.isEmpty()) {
            buildLog.warn("Reactor modules " + unbuilt + " are provided dependencies, such as annotation processors,"
                    + " but have no build output yet; their processors cannot run. Compile them once,"
                    + " e.g. with 'mvn compile', before starting watch.");
        }

        JavacInternals.openToPlugin();
        TaskInput.clearCache();

        MavenProject currentProject = session.getCurrentProject();
        List<WatchTarget> targets = new ArrayList<>();
        List<WatchJ2clPluginMojo> configuredMojos = new ArrayList<>();
        try {
            for (MavenProject application : applications) {
                // Expressions such as ${project.build.directory} resolve against the current project.
                session.setCurrentProject(application);
                WatchJ2clPluginMojo mojo = application == project ? this : configureFor(application);
                if (mojo != this) {
                    configuredMojos.add(mojo);
                }
                targets.add(mojo.prepareTarget(buildLog));
            }
            session.setCurrentProject(currentProject);
            doWatch(targets, buildLog);
        } finally {
            session.setCurrentProject(currentProject);
            targets.forEach(target -> target.context().close());
            configuredMojos.forEach(mojo -> mavenPluginManager.releaseMojo(mojo, mojo.mojoExecution));
        }
    }

    /** Returns this goal configured for {@code application}, as Maven would for {@code -pl application}. */
    private WatchJ2clPluginMojo configureFor(MavenProject application) throws MojoExecutionException {
        MojoDescriptor descriptor = mojoExecution.getMojoDescriptor();
        MojoExecution execution = new MojoExecution(
                descriptor, mojoExecution.getExecutionId(), MojoExecution.Source.CLI);
        execution.setConfiguration(effectiveConfiguration(application, descriptor, mojoExecution.getExecutionId()));
        try {
            return (WatchJ2clPluginMojo) mavenPluginManager.getConfiguredMojo(
                    org.apache.maven.plugin.Mojo.class, session, execution);
        } catch (PluginConfigurationException | PluginContainerException e) {
            throw new MojoExecutionException("Failed to configure j2cl:watch for " + application.getArtifactId(), e);
        }
    }

    /**
     * Builds the configuration Maven gives a command-line execution of this goal in {@code project}: the
     * {@code executionId} execution's configuration if the project declares one, otherwise the plugin-level
     * configuration, completed with the goal's parameter defaults. Mirrors Maven's own (non-exported)
     * {@code DefaultMojoExecutionConfigurator} and {@code DefaultLifecycleExecutionPlanCalculator}.
     */
    static Xpp3Dom effectiveConfiguration(MavenProject project, MojoDescriptor descriptor, String executionId) {
        Plugin plugin = project.getPlugin(descriptor.getPluginDescriptor().getPluginLookupKey());
        Object pomConfiguration = null;
        if (plugin != null) {
            PluginExecution execution = executionId == null ? null : plugin.getExecutionsAsMap().get(executionId);
            pomConfiguration = execution != null ? execution.getConfiguration() : plugin.getConfiguration();
        }
        Xpp3Dom configured = pomConfiguration instanceof Xpp3Dom dom
                ? new Xpp3Dom(dom) : new Xpp3Dom("configuration");

        Xpp3Dom defaults = new Xpp3Dom("configuration");
        PlexusConfiguration descriptorConfiguration = descriptor.getMojoConfiguration();
        for (PlexusConfiguration parameter : descriptorConfiguration.getChildren()) {
            String value = parameter.getValue(null);
            String defaultValue = parameter.getAttribute("default-value", null);
            if (value != null || defaultValue != null) {
                Xpp3Dom child = new Xpp3Dom(parameter.getName());
                child.setValue(value);
                if (defaultValue != null) {
                    child.setAttribute("default-value", defaultValue);
                }
                defaults.addChild(child);
            }
        }

        Xpp3Dom result = new Xpp3Dom("configuration");
        if (descriptor.getParameters() == null) {
            return result;
        }
        for (org.apache.maven.plugin.descriptor.Parameter parameter : descriptor.getParameters()) {
            Xpp3Dom value = configured.getChild(parameter.getName());
            if (value == null && parameter.getAlias() != null) {
                value = configured.getChild(parameter.getAlias());
            }
            value = Xpp3Dom.mergeXpp3Dom(value, defaults.getChild(parameter.getName()), Boolean.TRUE);
            if (value != null) {
                value = new Xpp3Dom(value, parameter.getName());
                String implementation = value.getAttribute("implementation");
                if ((implementation == null || implementation.isEmpty())
                        && parameter.getImplementation() != null && !parameter.getImplementation().isEmpty()) {
                    value.setAttribute("implementation", parameter.getImplementation());
                }
                result.addChild(value);
            }
        }
        return result;
    }

    /** Creates the build context and module graph for this mojo's project; the caller closes the context. */
    WatchTarget prepareTarget(BuildLog buildLog) throws MojoExecutionException {
        Map<String, org.apache.maven.artifact.Artifact> defaultDependencyReplacement = new HashMap<>();
        defaultDependencyReplacement.put("com.google.jsinterop:base", new DefaultArtifact(
                "org.kie.j2cl.tools.jsinterop", "jsinterop-base", "1.1.1",
                "compile", "jar", null, new DefaultArtifactHandler()
        ));
        defaultDependencyReplacement.put("org.gwtproject:gwt-user", null);
        defaultDependencyReplacement.put("org.gwtproject:gwt-dev", null);
        defaultDependencyReplacement.put("org.gwtproject:gwt-servlet", null);
        defaultDependencyReplacement.put("com.google.gwt:gwt-user", null);
        defaultDependencyReplacement.put("com.google.gwt:gwt-dev", null);
        defaultDependencyReplacement.put("com.google.gwt:gwt-servlet", null);

        ArtifactResolver artifactResolver = new ArtifactResolver(
                project, repoSystem, remoteRepos, repoSession, session,
                projectBuilder, defaultDependencyReplacement, buildLog,
                "IGNORE_MAVEN".equalsIgnoreCase(annotationProcessorMode)
        );

        boolean isWasm = "WASM".equalsIgnoreCase(backend);

        List<File> extraClasspath = Arrays.asList(
                getFileWithMavenCoords(isWasm ? jreWasmJar : jreJar),
                getFileWithMavenCoords(jsinteropAnnotationsJar),
                getFileWithMavenCoords(internalAnnotationsJar),
                getFileWithMavenCoords(jsinteropBaseJar),
                getFileWithMavenCoords(jspecify)
        );

        List<Artifact> extraJsZips;
        if (isWasm) {
            extraJsZips = List.of();
        } else {
            extraJsZips = Arrays.asList(
                    getMavenArtifactWithCoords(bootstrapJsZip),
                    getMavenArtifactWithCoords(jreJsZip)
            );
        }

        File bootstrapClasspathFile = getFileWithMavenCoords(
                isWasm ? this.bootstrapClasspathWasm : this.bootstrapClasspath);

        File wasmJreJsZip = isWasm
                ? getFileWithMavenCoords(this.jreWasmJsZip) : null;

        BuildConfig buildConfig = new BuildConfig(
                extraClasspath, extraJsZips, bootstrapClasspathFile,
                initialScriptFilename, webappDirectory,
                resolveWatchCompilationLevel(),
                defines, rewritePolyfills, translationsFile, watchEnableSourcemaps,
                languageOut, true, env,
                annotationProcessorsArgs,
                List.of(),
                backend, wasmEntryPoints, wasmJreJsZip
        );

        BuildContext buildContext = new BuildContext(
                project, buildConfig, artifactResolver,
                new PluginParameterExpressionEvaluator(session, mojoExecution)
        );
        try {
            buildContext.setWatchMode(true);
            buildContext.setIgnoreMavenAnnotationProcessors(
                    "IGNORE_MAVEN".equalsIgnoreCase(annotationProcessorMode));

            ReactorDependency reactorProject = new ReactorDependency(project, artifactResolver);

            List<File> xtbFiles =
                    XtbResolver.resolveTranslationsFiles(
                            translationsFile, defines, this.project.getBasedir(),
                            buildContext.getAdditionalXtbSearchPaths(), buildLog);
            for (File xtbFile : xtbFiles) {
                reactorProject.addAdditionalSourcePath(xtbFile.toPath());
            }

            return new WatchTarget(reactorProject, buildContext);
        } catch (RuntimeException e) {
            buildContext.close();
            throw e;
        }
    }

    /**
     * Returns the reactor projects, in build order, that build a J2CL application: non-POM projects that
     * declare this plugin in their own build plugins rather than only in plugin management.
     */
    /**
     * Returns the applications to watch. If no module declares the plugin, a single-module build of a non-POM
     * project is watched as it is (the goal was started by its coordinates); anything else is an error, as watching
     * an aggregator POM would wait for changes that are never compiled.
     */
    static List<MavenProject> selectWatchApplications(List<MavenProject> reactorProjects, String pluginKey)
            throws MojoFailureException {
        List<MavenProject> applications = findWatchApplications(reactorProjects, pluginKey);
        if (!applications.isEmpty()) {
            return applications;
        }
        if (reactorProjects.size() == 1 && !"pom".equals(reactorProjects.get(0).getPackaging())) {
            return reactorProjects;
        }
        throw new MojoFailureException("No J2CL application to watch: none of the " + reactorProjects.size()
                + " reactor projects " + reactorProjects.stream().map(MavenProject::getArtifactId).toList()
                + " is a non-pom module that declares " + pluginKey + " in its <build><plugins>."
                + " Modules that only have the plugin in <pluginManagement> are libraries."
                + " Activate the profile that adds the application module (for example -P <profile>),"
                + " or select it with -pl.");
    }

    static List<MavenProject> findWatchApplications(List<MavenProject> reactorProjects, String pluginKey) {
        return reactorProjects.stream()
                .filter(p -> !"pom".equals(p.getPackaging()))
                .filter(p -> p.getBuildPlugins().stream().anyMatch(plugin -> pluginKey.equals(plugin.getKey())))
                .toList();
    }

    private String resolveWatchCompilationLevel() {
        if (watchCompilationLevel != null) {
            return watchCompilationLevel;
        }
        return compilationLevel;
    }

    void runPipeline(ReactorDependency project, BuildContext buildContext, BuildLog buildLog) {
        if ("WASM".equalsIgnoreCase(buildContext.getConfig().backend())) {
            new WasmFinalTask(project, buildContext, buildLog).runTask().join();
        } else if ("BUNDLE_JAR".equalsIgnoreCase(buildContext.getConfig().compilationLevel())) {
            new BundleJarTask(project, buildContext, buildLog).runTask().join();
        } else {
            new FinalTask(project, buildContext, buildLog).runTask().join();
        }
    }

    void doWatch(ReactorDependency project, BuildContext buildContext, BuildLog buildLog) {
        doWatch(List.of(new WatchTarget(project, buildContext)), buildLog);
    }

    void doWatch(List<WatchTarget> targets, BuildLog buildLog) {
        for (WatchTarget target : targets) {
            buildLog.info(targets.size() > 1
                    ? "Running initial compilation of " + target.name() + "..." : "Running initial compilation...");
            if (targets.size() > 1) {
                // In-memory task results are keyed by module only; each application has its own output tree.
                TaskInput.clearCache();
            }
            try {
                ReactorCacheInvalidation.invalidate(target.root(), target.context().getOutputDirectory());
                runPipeline(target.root(), target.context(), buildLog);
                buildLog.info("Initial compilation complete.");
            } catch (Exception e) {
                buildLog.error("Initial compilation failed: " + e.getMessage());
            }
        }

        Set<Path> uniqueSourcePaths = new LinkedHashSet<>();
        Set<String> visitedModules = new HashSet<>();
        for (WatchTarget target : targets) {
            List<Path> paths = new ArrayList<>(target.root().getWatchSourcePaths());
            collectReactorSourcePaths(target.root(), paths, visitedModules);
            uniqueSourcePaths.addAll(paths);
        }
        List<Path> sourcePaths = new ArrayList<>(uniqueSourcePaths);
        if (sourcePaths.isEmpty()) {
            buildLog.warn("No source directories to watch");
            return;
        }

        try (WatchService watcher = FileSystems.getDefault().newWatchService()) {
            Map<WatchKey, Path> keyToDir = new HashMap<>();
            Set<String> registered = new HashSet<>();
            for (WatchTarget target : targets) {
                registerReactorSources(target.root(), watcher, keyToDir, registered);
            }
            sourcePaths.forEach(root -> buildLog.info("Watching: " + root));

            buildLog.info("Watching for changes... (press Ctrl+C to stop)");

            while (true) {
                WatchKey key = watcher.take();
                Path dir = keyToDir.get(key);
                if (dir == null) {
                    key.cancel();
                    continue;
                }

                Set<String> changedFiles = new LinkedHashSet<>();
                drainEvents(key, dir, changedFiles, watcher, keyToDir, sourcePaths);

                Thread.sleep(200);
                WatchKey extraKey;
                while ((extraKey = watcher.poll()) != null) {
                    Path extraDir = keyToDir.get(extraKey);
                    if (extraDir != null) {
                        drainEvents(extraKey, extraDir, changedFiles, watcher, keyToDir, sourcePaths);
                    } else {
                        extraKey.cancel();
                    }
                }

                if (changedFiles.isEmpty()) {
                    continue;
                }

                logChangedFiles(buildLog, changedFiles);

                Set<String> pendingChanges = rebuildAndMonitor(
                        targets, buildLog, changedFiles, watcher, keyToDir, sourcePaths);

                while (!pendingChanges.isEmpty()) {
                    logChangedFiles(buildLog, pendingChanges);
                    pendingChanges = rebuildAndMonitor(
                            targets, buildLog, pendingChanges, watcher, keyToDir, sourcePaths);
                }
            }
        } catch (InterruptedException e) {
            buildLog.info("Watch interrupted, stopping.");
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            buildLog.error("Watch service error: " + e.getMessage());
            throw new RuntimeException("Watch service failed", e);
        }
    }

    private void logChangedFiles(BuildLog buildLog, Set<String> changedFiles) {
        buildLog.info("Detected changes in " + changedFiles.size() + " file(s):");
        changedFiles.stream().limit(10).forEach(f -> buildLog.info("  " + f));
        if (changedFiles.size() > 10) {
            buildLog.info("  ... and " + (changedFiles.size() - 10) + " more");
        }
    }

    Set<String> rebuildAndMonitor(ReactorDependency project, BuildContext buildContext,
                                          BuildLog buildLog, Set<String> changedFiles,
                                          WatchService watcher, Map<WatchKey, Path> keyToDir, List<Path> sourcePaths)
            throws InterruptedException {
        return rebuildAndMonitor(List.of(new WatchTarget(project, buildContext)), buildLog, changedFiles,
                watcher, keyToDir, sourcePaths);
    }

    Set<String> rebuildAndMonitor(List<WatchTarget> targets, BuildLog buildLog, Set<String> changedFiles,
                                  WatchService watcher, Map<WatchKey, Path> keyToDir, List<Path> sourcePaths)
            throws InterruptedException {
        Thread buildThread = Thread.ofVirtual().name("j2cl-rebuild").start(() ->
                rebuild(targets, buildLog, changedFiles));

        Set<String> pendingChanges = new LinkedHashSet<>();
        while (buildThread.isAlive()) {
            WatchKey pendingKey = watcher.poll(200, TimeUnit.MILLISECONDS);
            if (pendingKey != null) {
                Path pendingDir = keyToDir.get(pendingKey);
                if (pendingDir != null) {
                    drainEvents(pendingKey, pendingDir, pendingChanges, watcher, keyToDir, sourcePaths);
                } else {
                    pendingKey.cancel();
                }
            }
        }
        buildThread.join();

        // Drain events queued at the end of the build as well.
        Thread.sleep(200);
        WatchKey staleKey;
        while ((staleKey = watcher.poll()) != null) {
            Path staleDir = keyToDir.get(staleKey);
            if (staleDir != null) {
                drainEvents(staleKey, staleDir, pendingChanges, watcher, keyToDir, sourcePaths);
            } else {
                staleKey.cancel();
            }
        }

        // These are new events, even when their paths also triggered the current build.
        // Dropping matching paths would lose edits made after the compiler read the file.
        return pendingChanges;
    }

    /** Rebuilds the applications whose module graph contains a changed file, one after another. */
    void rebuild(List<WatchTarget> targets, BuildLog buildLog, Set<String> changedFiles) {
        if (targets.size() == 1) {
            WatchTarget target = targets.get(0);
            rebuild(target.root(), target.context(), buildLog, changedFiles);
            return;
        }
        if (targets.stream().anyMatch(target -> hasModelChange(target.root(), changedFiles, new HashSet<>()))) {
            buildLog.warn("Maven POM changed; restart watch to reload profiles and resource configuration.");
            return;
        }
        for (WatchTarget target : targets) {
            if (findChangedModules(target.root(), changedFiles, new HashSet<>()).isEmpty()) {
                continue;
            }
            buildLog.info("Rebuilding " + target.name());
            TaskInput.clearCache();
            rebuild(target.root(), target.context(), buildLog, changedFiles);
        }
    }

    void rebuild(ReactorDependency project, BuildContext buildContext,
                         BuildLog buildLog, Set<String> changedFiles) {
        if (hasModelChange(project, changedFiles, new HashSet<>())) {
            buildLog.warn("Maven POM changed; restart watch to reload profiles and resource configuration.");
            return;
        }
        buildLog.info("Recompiling...");
        long start = System.currentTimeMillis();

        Set<String> changedModules = findChangedModules(project, changedFiles, new HashSet<>());
        Set<String> dirtyModules = findDirtyModules(project, changedModules, new HashSet<>());

        clearDirtyModules(project, buildContext, dirtyModules, new HashSet<>());
        buildContext.resetFailed();

        try {
            ReactorCacheInvalidation.invalidate(project, buildContext.getOutputDirectory());
            runPipeline(project, buildContext, buildLog);
            long elapsed = System.currentTimeMillis() - start;
            buildLog.info(String.format("Recompilation complete in %.1fs", elapsed / 1000.0));
        } catch (Exception e) {
            buildLog.error("Recompilation failed: " + e.getMessage());
            buildLog.info("Waiting for next change...");
        }
    }

    private boolean hasModelChange(ReactorDependency dep, Set<String> changedFiles, Set<String> visited) {
        if (!visited.add(dep.key())) return false;
        for (var project : dep.getResourceProjects()) {
            for (var current = project; current != null; current = current.getParent()) {
                if (current.getFile() != null && changedFiles.stream().map(Path::of)
                        .map(p -> p.toAbsolutePath().normalize())
                        .anyMatch(current.getFile().toPath().toAbsolutePath().normalize()::equals)) return true;
            }
        }
        return dep.getDependencies().stream().filter(ReactorDependency.class::isInstance)
                .map(ReactorDependency.class::cast).anyMatch(child -> hasModelChange(child, changedFiles, visited));
    }

    private Set<String> findChangedModules(ReactorDependency dep, Set<String> changedFiles, Set<String> visited) {
        Set<String> result = new HashSet<>();
        collectChangedModules(dep, changedFiles, result, visited);
        return result;
    }

    private void collectChangedModules(ReactorDependency dep, Set<String> changedFiles,
                                       Set<String> result, Set<String> visited) {
        if (!visited.add(dep.key())) return;
        for (Path sourcePath : dep.getWatchSourcePaths()) {
            Path sourceDir = sourcePath.toAbsolutePath().normalize();
            if (changedFiles.stream().map(Path::of).map(p -> p.toAbsolutePath().normalize())
                    .anyMatch(p -> p.startsWith(sourceDir) || sourceDir.startsWith(p))) {
                result.add(dep.key());
                break;
            }
        }
        for (Dependency child : dep.getDependencies()) {
            if (child instanceof ReactorDependency reactorChild) {
                collectChangedModules(reactorChild, changedFiles, result, visited);
            }
        }
    }

    private Set<String> findDirtyModules(ReactorDependency dep, Set<String> changedModules, Set<String> visited) {
        Set<String> dirty = new HashSet<>();
        computeDirty(dep, changedModules, dirty, visited);
        return dirty;
    }

    private boolean computeDirty(ReactorDependency dep, Set<String> changedModules,
                                 Set<String> dirty, Set<String> visited) {
        if (!visited.add(dep.key())) return dirty.contains(dep.key());

        boolean isDirty = changedModules.contains(dep.key());

        for (Dependency child : dep.getDependencies()) {
            if (child instanceof ReactorDependency reactorChild) {
                if (computeDirty(reactorChild, changedModules, dirty, visited)) {
                    isDirty = true;
                }
            }
        }

        if (isDirty) {
            dirty.add(dep.key());
        }
        return isDirty;
    }

    private void clearDirtyModules(ReactorDependency dep, BuildContext buildContext,
                                   Set<String> dirtyModules, Set<String> visited) {
        if (!visited.add(dep.key())) return;

        if (dirtyModules.contains(dep.key())) {
            TaskInput.clearCacheForDependency(dep.key());
            deleteSuccessMarkers(buildContext.getOutputDirectory().resolve(dep.key()));
        }

        for (Dependency child : dep.getDependencies()) {
            if (child instanceof ReactorDependency reactorChild) {
                clearDirtyModules(reactorChild, buildContext, dirtyModules, visited);
            }
        }
    }

    private void deleteSuccessMarkers(Path projectOutputDir) {
        if (!Files.exists(projectOutputDir)) return;
        try (java.util.stream.Stream<Path> walk = Files.walk(projectOutputDir)) {
            walk.filter(p -> p.getFileName().toString().equals(".success"))
                    .forEach(p -> {
                        try { Files.delete(p); } catch (IOException ignored) {}
                    });
        } catch (IOException ignored) {}
    }

    private void collectReactorSourcePaths(ReactorDependency dep, List<Path> paths, Set<String> visited) {
        for (Dependency child : dep.getDependencies()) {
            if (child instanceof ReactorDependency reactorChild && visited.add(reactorChild.key())) {
                paths.addAll(reactorChild.getWatchSourcePaths());
                collectReactorSourcePaths(reactorChild, paths, visited);
            }
        }
    }

    private void registerReactorSources(ReactorDependency dep, WatchService watcher,
                                        Map<WatchKey, Path> keyToDir, Set<String> visited) throws IOException {
        if (!visited.add(dep.key())) return;
        // Only roots that exist when watch starts are watched: new roots and POM changes need a restart.
        for (Path source : dep.getWatchSourcePaths()) {
            Path root = source.toAbsolutePath().normalize();
            if (Files.isDirectory(root)) {
                registerRecursive(watcher, root, keyToDir);
            } else if (Files.isRegularFile(root) && root.getParent() != null) {
                // A single file (POM, filter, translation) is watched through its directory; drainEvents keeps
                // only the events for the file itself.
                Path parent = root.getParent();
                keyToDir.put(parent.register(watcher, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE), parent);
            }
        }
        for (Dependency child : dep.getDependencies()) {
            if (child instanceof ReactorDependency reactorChild) {
                registerReactorSources(reactorChild, watcher, keyToDir, visited);
            }
        }
    }

    private void registerRecursive(WatchService watcher, Path root, Map<WatchKey, Path> keyToDir) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                WatchKey key = dir.register(watcher, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE);
                keyToDir.put(key, dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void drainEvents(WatchKey key, Path dir, Set<String> changedFiles,
                             WatchService watcher, Map<WatchKey, Path> keyToDir, List<Path> sourcePaths) {
        for (WatchEvent<?> event : key.pollEvents()) {
            WatchEvent.Kind<?> kind = event.kind();
            if (kind == OVERFLOW) continue;

            @SuppressWarnings("unchecked")
            Path name = ((WatchEvent<Path>) event).context();
            Path child = dir.resolve(name).toAbsolutePath().normalize();
            if (sourcePaths.stream().map(p -> p.toAbsolutePath().normalize())
                    .noneMatch(child::startsWith)) continue;
            changedFiles.add(child.toString());

            if (kind == ENTRY_CREATE && Files.isDirectory(child)) {
                // A new package inside a watched root.
                try {
                    registerRecursive(watcher, child, keyToDir);
                } catch (IOException ignored) {}
            }
        }
        if (!key.reset()) {
            keyToDir.remove(key);
        }
    }
}
