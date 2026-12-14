package org.treblereel.j2cl.plugin.context;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.maven.plugin.PluginParameterExpressionEvaluator;
import org.apache.maven.project.MavenProject;
import org.treblereel.j2cl.plugin.config.Config;
import org.treblereel.j2cl.plugin.config.ConfigurationFingerprint;
import org.treblereel.j2cl.plugin.model.Dependency;
import org.treblereel.j2cl.plugin.model.JarDependency;
import org.treblereel.j2cl.plugin.task.OutputTypes;
import org.treblereel.j2cl.plugin.tools.APTProcessors;
import org.treblereel.j2cl.plugin.tools.AptPath;

public class BuildContext implements AutoCloseable {

  private final static String CACHE_DIRECTORY = "j2cl-plugin-cache";

  private final ArtifactResolver artifactResolver;
  private final Config config;
  private final MavenProject project;

  private final AtomicBoolean failed = new AtomicBoolean(false);
  private final Map<OutputTypes, String> configurationHashes = new ConcurrentHashMap<>();

  public String configurationHash(OutputTypes type) {
    return configurationHashes.computeIfAbsent(type, key -> ConfigurationFingerprint.hash(
            config, key, compilerConfiguration()));
  }

  private final Map<String, String> jarHashes = new ConcurrentHashMap<>();

  /**
   * A dependency's content hash. A jar's is computed once per version of its file (path, size, modification time):
   * every stage of every dependency that compiles against it asks for it.
   */
  public String dependencyHash(Dependency dependency) {
    if (dependency instanceof JarDependency jar && jar.bytecodeJar() != null) {
      File file = jar.bytecodeJar();
      String version = file.getAbsolutePath() + '\n' + file.length() + '\n' + file.lastModified();
      return jarHashes.computeIfAbsent(version, key -> jar.getHash());
    }
    return dependency.getHash();
  }

  private SharedCache sharedCache;
  private final Map<String, Boolean> shareable = new ConcurrentHashMap<>();

  /** The cache shared with other builds ({@code sharedCacheDir}), or null if this build keeps everything to itself. */
  public SharedCache getSharedCache() {
    return sharedCache;
  }

  public void setSharedCache(SharedCache sharedCache) {
    this.sharedCache = sharedCache;
  }

  /**
   * Whether a dependency's stages go to the shared cache: a jar whose dependencies are all jars, so that its stages
   * read nothing but jars and the build configuration. A dependency on a module of the reactor keeps it local.
   */
  public boolean isShared(Dependency dependency) {
    if (sharedCache == null || !(dependency instanceof JarDependency)) {
      return false;
    }
    return shareable.computeIfAbsent(dependency.key(), key -> onlyJars(dependency, new java.util.HashSet<>()));
  }

  private static boolean onlyJars(Dependency dependency, java.util.Set<String> visited) {
    for (Dependency child : dependency.getDependencies()) {
      if (!(child instanceof JarDependency)) {
        return false;
      }
      if (visited.add(child.key()) && !onlyJars(child, visited)) {
        return false;
      }
    }
    return true;
  }

  private volatile DependencyGraph dependencyGraph;

  /** The dependency graph of the build about to run; set by {@link ReactorCacheInvalidation} before each build. */
  public void setDependencyGraph(DependencyGraph dependencyGraph) {
    this.dependencyGraph = dependencyGraph;
  }

  /**
   * The jars a dependency compiles against, directly or transitively, by key, with the hash of each one's contents:
   * read from the build's dependency graph and computed once per dependency per build.
   */
  public SortedMap<String, String> dependencyFingerprint(Dependency dependency) {
    DependencyGraph graph = dependencyGraph;
    if (graph == null) {
      synchronized (this) {
        if (dependencyGraph == null) {
          dependencyGraph = DependencyGraph.collect(dependency);
        }
        graph = dependencyGraph;
      }
    }
    return graph.jarFingerprint(dependency, this::dependencyHash);
  }

  private String compilerConfiguration() {
    Map<String, String> settings = new TreeMap<>();
    settings.put("ignoreMavenAnnotationProcessors", Boolean.toString(ignoreMavenAnnotationProcessors));
    settings.put("watchMode", Boolean.toString(watchMode));
    List<MavenProject> projects = new ArrayList<>();
    projects.add(project);
    if (artifactResolver != null) {
      projects.addAll(artifactResolver.getUpstreamProjects());
    }
    for (MavenProject current : projects) {
      var plugin = current.getPlugin("org.apache.maven.plugins:maven-compiler-plugin");
      if (plugin != null && !ignoreMavenAnnotationProcessors) {
        settings.put(current.getId(), String.valueOf(plugin.getConfiguration()) + plugin.getExecutions().stream()
                .map(execution -> execution.getId() + ":" + execution.getConfiguration()).toList());
      }
    }
    return new com.google.gson.Gson().toJson(settings);
  }

  private final PluginParameterExpressionEvaluator evaluator;

  public BuildContext(MavenProject project, Config config, ArtifactResolver artifactResolver, PluginParameterExpressionEvaluator evaluator) {
    this.artifactResolver = artifactResolver;
    this.project = project;
    this.config = config;
    this.evaluator = evaluator;
  }


  public ArtifactResolver getArtifactResolver() {
    return artifactResolver;
  }

  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

  public ExecutorService executor() {
    return executor;
  }

  public Config getConfig() {
    return config;
  }

  public List<AptPath> getAPTProcessorPaths(MavenProject project, boolean tests) {
    if (ignoreMavenAnnotationProcessors) {
      return List.of();
    }
    return APTProcessors.getAPTProcessorPaths(project, artifactResolver, evaluator, tests);
  }

  public boolean isIgnoreMavenAnnotationProcessors() {
    return ignoreMavenAnnotationProcessors;
  }

  public void setIgnoreMavenAnnotationProcessors(boolean ignore) {
    this.ignoreMavenAnnotationProcessors = ignore;
  }

  public void markFailed() {
    failed.set(true);
  }

  public void resetFailed() {
    failed.set(false);
  }

  public boolean hasFailed() {
    return failed.get();
  }

  @Override
  public void close() {
    executor.shutdown();
  }

  public Path getOutputDirectory() {
    return Path.of(project.getBuild().getDirectory(), CACHE_DIRECTORY);
  }

  public java.io.File getProjectBaseDir() {
    return project.getBasedir();
  }

  private boolean ignoreMavenAnnotationProcessors;
  private boolean watchMode;

  public boolean isWatchMode() {
    return watchMode;
  }

  public void setWatchMode(boolean watchMode) {
    this.watchMode = watchMode;
  }

  private final List<Path> additionalXtbSearchPaths = new ArrayList<>();

  public List<Path> getAdditionalXtbSearchPaths() {
    return additionalXtbSearchPaths;
  }

  public void addXtbSearchPath(Path path) {
    if (!additionalXtbSearchPaths.contains(path)) {
      additionalXtbSearchPaths.add(path);
    }
  }
}
