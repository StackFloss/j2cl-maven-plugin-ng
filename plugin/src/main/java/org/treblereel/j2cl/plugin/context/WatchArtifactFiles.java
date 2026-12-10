package org.treblereel.j2cl.plugin.context;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import org.apache.maven.RepositoryUtils;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.project.MavenProject;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.ArtifactResult;

/**
 * Supplies the files of dependencies that Maven only collected for {@code j2cl:watch}.
 * <p>
 * Watch compiles reactor modules from their sources, so it asks Maven to collect the dependency graph, which needs
 * POMs only, instead of resolving it, which would need a jar for every reactor module and fails when the modules were
 * never installed. External artifacts are then resolved here. A reactor module gets the output it left in its
 * build directory, if any: its packaged jar or its classes, which annotation processors from the reactor need.
 */
public final class WatchArtifactFiles {

    @FunctionalInterface
    interface Resolver {
        List<ArtifactResult> resolve(List<ArtifactRequest> requests) throws ArtifactResolutionException;
    }

    private WatchArtifactFiles() {
    }

    /**
     * Sets the files of the collected dependencies of {@code projects}.
     *
     * @return the reactor modules used as {@code provided} dependencies (annotation processors) that have no build
     * output yet, so they cannot run until the module is compiled
     */
    public static Set<String> resolve(Collection<MavenProject> projects, Collection<MavenProject> reactor,
                                      RepositorySystem system, RepositorySystemSession session)
            throws MojoExecutionException {
        return resolve(projects, reactor, requests -> system.resolveArtifacts(session, requests));
    }

    static Set<String> resolve(Collection<MavenProject> projects, Collection<MavenProject> reactor,
                               Resolver resolver) throws MojoExecutionException {
        Set<String> unbuilt = new TreeSet<>();
        for (MavenProject project : projects) {
            Map<String, List<Artifact>> missing = new LinkedHashMap<>();
            Map<Artifact, Boolean> seen = new IdentityHashMap<>();
            Stream.concat(project.getArtifacts().stream(),
                            project.getDependencyArtifacts() == null ? Stream.empty()
                                    : project.getDependencyArtifacts().stream())
                    .filter(artifact -> seen.put(artifact, Boolean.TRUE) == null)
                    .filter(artifact -> artifact.getFile() == null)
                    .forEach(artifact -> {
                        MavenProject module = reactorModule(artifact, reactor);
                        if (module != null) {
                            artifact.setFile(buildOutput(module, artifact));
                            if (artifact.getFile() == null && Artifact.SCOPE_PROVIDED.equals(artifact.getScope())) {
                                unbuilt.add(module.getArtifactId());
                            }
                        } else {
                            missing.computeIfAbsent(artifact.getId(), id -> new ArrayList<>()).add(artifact);
                        }
                    });
            if (missing.isEmpty()) {
                continue;
            }
            List<ArtifactRequest> requests = missing.values().stream()
                    .map(artifacts -> new ArtifactRequest(RepositoryUtils.toArtifact(artifacts.get(0)),
                            project.getRemoteProjectRepositories(), null))
                    .toList();
            try {
                List<ArtifactResult> results = resolver.resolve(requests);
                List<List<Artifact>> targets = new ArrayList<>(missing.values());
                for (int i = 0; i < results.size(); i++) {
                    File file = results.get(i).getArtifact().getFile();
                    targets.get(i).forEach(artifact -> artifact.setFile(file));
                }
            } catch (ArtifactResolutionException e) {
                throw new MojoExecutionException(
                        "Failed to resolve dependencies of " + project.getArtifactId() + ": " + e.getMessage(), e);
            }
        }
        return unbuilt;
    }

    /** Returns the reactor module {@code artifact} refers to, comparing base versions, or {@code null}. */
    static MavenProject reactorModule(Artifact artifact, Collection<MavenProject> reactor) {
        return reactor.stream()
                .filter(p -> p.getGroupId().equals(artifact.getGroupId())
                        && p.getArtifactId().equals(artifact.getArtifactId())
                        && p.getVersion().equals(artifact.getBaseVersion()))
                .findFirst().orElse(null);
    }

    /** Returns what {@code module} left in its build directory for {@code artifact}, or {@code null}. */
    static File buildOutput(MavenProject module, Artifact artifact) {
        String classifier = artifact.getClassifier();
        boolean tests = "tests".equals(classifier) || "test-jar".equals(artifact.getType());
        if (classifier == null || classifier.isEmpty() || tests) {
            String extension = artifact.getArtifactHandler() == null ? "jar"
                    : Objects.requireNonNullElse(artifact.getArtifactHandler().getExtension(), "jar");
            File packaged = new File(module.getBuild().getDirectory(), module.getBuild().getFinalName()
                    + (tests ? "-tests" : "") + "." + extension);
            if (packaged.isFile()) {
                return packaged;
            }
            File classes = new File(tests ? module.getBuild().getTestOutputDirectory()
                    : module.getBuild().getOutputDirectory());
            if (classes.isDirectory()) {
                return classes;
            }
        }
        return null;
    }
}
