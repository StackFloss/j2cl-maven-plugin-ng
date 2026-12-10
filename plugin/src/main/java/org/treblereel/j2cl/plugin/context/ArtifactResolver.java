package org.treblereel.j2cl.plugin.context;

import java.io.File;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.maven.execution.MavenSession;
import org.apache.maven.execution.ProjectDependencyGraph;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.project.DefaultProjectBuildingRequest;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuilder;
import org.apache.maven.project.ProjectBuildingException;
import org.apache.maven.project.ProjectBuildingRequest;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.ArtifactType;
import org.eclipse.aether.artifact.ArtifactTypeRegistry;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.artifact.DefaultArtifactType;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.util.artifact.SubArtifact;
import org.treblereel.j2cl.plugin.log.BuildLog;
import org.treblereel.j2cl.plugin.model.Dependency;
import org.treblereel.j2cl.plugin.model.JarDependency;
import org.treblereel.j2cl.plugin.model.ReactorDependency;

public class ArtifactResolver {

    private final Map<String, org.apache.maven.artifact.Artifact> defaultDependencyReplacement;
    private final MavenProject project;
    private final List<RemoteRepository> remoteRepos;
    private final RepositorySystemSession repoSession;
    private final RepositorySystem repositorySystem;
    private final Set<MavenProject> reactorProjects;
    private final BuildLog logger;
    private final ProjectDependencyGraph dependencyGraph;
    private final ProjectBuilder projectBuilder;
    private final MavenSession mavenSession;
    private final DependencyMediation dependencyMediation;
    private final boolean includeCompileSourceRoots;

    public MavenSession getMavenSession() {
        return mavenSession;
    }

    public boolean isIncludeCompileSourceRoots() {
        return includeCompileSourceRoots;
    }

    public ArtifactResolver(MavenProject project, RepositorySystem repoSystem, List<RemoteRepository> remoteRepos, RepositorySystemSession repoSession,
                            MavenSession session, ProjectBuilder projectBuilder, Map<String, org.apache.maven.artifact.Artifact> defaultDependencyReplacement, BuildLog logger) {
        this(project, repoSystem, remoteRepos, repoSession, session, projectBuilder,
                defaultDependencyReplacement, logger, false);
    }

    public ArtifactResolver(MavenProject project, RepositorySystem repoSystem, List<RemoteRepository> remoteRepos, RepositorySystemSession repoSession,
                            MavenSession session, ProjectBuilder projectBuilder, Map<String, org.apache.maven.artifact.Artifact> defaultDependencyReplacement,
                            BuildLog logger, boolean includeCompileSourceRoots) {
        this.includeCompileSourceRoots = includeCompileSourceRoots;
        this.project = project;
        this.repositorySystem = repoSystem;
        this.remoteRepos = remoteRepos;
        this.repoSession = repoSession;
        this.mavenSession = session;
        this.reactorProjects = new HashSet<>(session.getAllProjects());
        this.projectBuilder = projectBuilder;
        this.defaultDependencyReplacement = defaultDependencyReplacement;
        this.dependencyGraph = session.getProjectDependencyGraph();
        this.logger = logger;
        this.dependencyMediation = new DependencyMediation(project.getArtifacts());
    }

    public Collection<Dependency> getDependencies(org.apache.maven.artifact.Artifact artifact) {
        ProjectBuildingRequest req =
                new DefaultProjectBuildingRequest(mavenSession.getProjectBuildingRequest());
        req.setResolveDependencies(true);
        req.setRepositorySession(mavenSession.getRepositorySession());
        try {
            MavenProject dependencyProject = projectBuilder.build(artifact, req).getProject();

            return dependencyProject.getArtifacts().stream()
                    .filter(a -> {
                        String scope = a.getScope();
                        return scope == null
                                || org.apache.maven.artifact.Artifact.SCOPE_COMPILE.equals(scope)
                                || org.apache.maven.artifact.Artifact.SCOPE_RUNTIME.equals(scope);
                    })
                    // Building a dependency POM in isolation loses dependency management, exclusions, and
                    // conflict resolution from the root project. Re-apply Maven's already-resolved graph before
                    // recursively processing it, otherwise different branches can contribute different versions
                    // of the same Closure module.
                    .map(a -> dependencyMediation.mediate(artifact, a))
                    .filter(Objects::nonNull)
                    .map(this::toDependency)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        } catch (ProjectBuildingException e) {
            throw new RuntimeException("Failed to build project for artifact " + artifact, e);
        }
    }

    /** Converts a Maven artifact while consistently applying configured replacements. */
    public Dependency toDependency(org.apache.maven.artifact.Artifact artifact) {
        String key = artifact.getGroupId() + ":" + artifact.getArtifactId();
        if (defaultDependencyReplacement.containsKey(key)) {
            org.apache.maven.artifact.Artifact replacement = defaultDependencyReplacement.get(key);
            return replacement == null ? null : new JarDependency(getDependency(replacement), this);
        }
        if (isInReactor(artifact) && !artifact.hasClassifier() && "jar".equals(artifact.getType())) {
            return new ReactorDependency(getMavenProject(artifact), this);
        }
        return new JarDependency(artifact, this);
    }

    public org.apache.maven.artifact.Artifact getDependency(org.apache.maven.artifact.Artifact mavenArtifact) {
        Artifact aetherArtifact = new DefaultArtifact(
                mavenArtifact.getGroupId(),
                mavenArtifact.getArtifactId(),
                mavenArtifact.getClassifier(),
                mavenArtifact.getType(),
                mavenArtifact.getVersion()
        );

        ArtifactRequest request = new ArtifactRequest();
        request.setArtifact(aetherArtifact);
        request.setRepositories(project.getRemoteProjectRepositories());

        try {
            ArtifactResult result = repositorySystem.resolveArtifact(repoSession, request);
            Artifact resolved = result.getArtifact();

            org.apache.maven.artifact.Artifact resolvedMavenArtifact =
                    new org.apache.maven.artifact.DefaultArtifact(
                            resolved.getGroupId(),
                            resolved.getArtifactId(),
                            resolved.getVersion(),
                            mavenArtifact.getScope(),
                            resolved.getExtension(),
                            resolved.getClassifier(),
                            mavenArtifact.getArtifactHandler()
                    );
            resolvedMavenArtifact.setFile(resolved.getFile());

            return resolvedMavenArtifact;
        } catch (Exception e) {
            throw new RuntimeException("Failed to resolve " + mavenArtifact, e);
        }
    }

    public List<MavenProject> getUpstreamProjects() {
        return dependencyGraph.getUpstreamProjects(project, true);
    }

    public List<ReactorDependency> getReactorDependencies(MavenProject project) {
        return dependencyGraph.getUpstreamProjects(project, false)
                .stream()
                .filter(dependency -> dependency.getPackaging().equals("jar"))
                .map(d -> new ReactorDependency(ensureDependenciesResolved(d), this))
                .collect(Collectors.toList());
    }

    public boolean isInReactor(org.apache.maven.artifact.Artifact artifact) {
        return isInReactor(artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion());
    }

    public boolean isInReactor(Artifact artifact) {
        return isInReactor(artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion());
    }

    public boolean isInReactor(String groupId, String artifactId, String version) {
        for (MavenProject project : reactorProjects) {
            if (project.getGroupId().equals(groupId)
                    && project.getArtifactId().equals(artifactId)
                    && project.getVersion().equals(version)) {
                return true;
            }
        }
        return false;
    }

    public MavenProject getMavenProject(org.apache.maven.artifact.Artifact artifact) {
        return getMavenProject(artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion());
    }

    public MavenProject getMavenProject(Artifact artifact) {
        return getMavenProject(artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion());
    }

    public MavenProject getMavenProject(String groupId, String artifactId, String version) {
        for (MavenProject project : reactorProjects) {
            if (project.getGroupId().equals(groupId)
                    && project.getArtifactId().equals(artifactId)
                    && project.getVersion().equals(version)) {
                return ensureDependenciesResolved(project);
            }
        }
        throw new RuntimeException("Failed to resolve " + groupId + ":" + artifactId + ":" + version);
    }

    private MavenProject ensureDependenciesResolved(MavenProject project) {
        if (project.getDependencyArtifacts() != null) {
            return project;
        }
        try {
            ProjectBuildingRequest req =
                    new DefaultProjectBuildingRequest(mavenSession.getProjectBuildingRequest());
            req.setResolveDependencies(true);
            req.setRepositorySession(mavenSession.getRepositorySession());
            MavenProject resolved = projectBuilder.build(project.getFile(), req).getProject();
            Set<org.apache.maven.artifact.Artifact> depArtifacts = resolved.getDependencyArtifacts();
            if (depArtifacts == null && resolved.getArtifacts() != null) {
                Set<String> directDepKeys = project.getDependencies().stream()
                        .map(d -> d.getGroupId() + ":" + d.getArtifactId())
                        .collect(Collectors.toCollection(LinkedHashSet::new));
                depArtifacts = resolved.getArtifacts().stream()
                        .filter(a -> directDepKeys.contains(a.getGroupId() + ":" + a.getArtifactId()))
                        .collect(Collectors.toCollection(LinkedHashSet::new));
            }
            if (depArtifacts == null) {
                depArtifacts = Set.of();
            }
            project.setDependencyArtifacts(depArtifacts);
            return project;
        } catch (ProjectBuildingException e) {
            throw new RuntimeException(
                    "Failed to resolve dependencies for " + project.getArtifactId(), e);
        }
    }


    public org.eclipse.aether.graph.Dependency getDependencyWithMavenCoords(String coords) {
        ArtifactRequest request = new ArtifactRequest()
                .setRepositories(remoteRepos)
                .setArtifact(new DefaultArtifact(coords));
        try {
            org.eclipse.aether.graph.Dependency dependency =
                    new org.eclipse.aether.graph.Dependency(repositorySystem.resolveArtifact(repoSession, request).getArtifact(),
                            "compile");
            return dependency;
        } catch (ArtifactResolutionException e) {
            throw new RuntimeException("Failed to find artifact " + coords, e);
        }
    }

    public File resolveByteCodeJar(Artifact artifact) {
        ArtifactRequest req = new ArtifactRequest();
        req.setArtifact(artifact);
        req.setRepositories(remoteRepos);

        try {
            ArtifactResult res = repositorySystem.resolveArtifact(repoSession, req);
            Artifact resolved = res.getArtifact();
            File file = resolved.getFile();
            if (file == null || !file.isFile()) {
                throw new IllegalStateException("Resolved artifact has no file: " + resolved);
            }
            return file;
        } catch (ArtifactResolutionException e) {
            throw new RuntimeException("Failed to resolve " + artifact, e);
        }
    }

    public File resolveSourcesJar(Artifact artifact) {
        Artifact target = ("sources".equals(artifact.getClassifier()) && "jar".equals(artifact.getExtension()))
                ? artifact
                : new SubArtifact(artifact, null, "jar");

        ArtifactRequest req = new ArtifactRequest()
                .setArtifact(target)
                .setRepositories(remoteRepos);

        try {
            ArtifactResult res = repositorySystem.resolveArtifact(repoSession, req);
            File file = res.getArtifact().getFile();
            if (file == null || !file.isFile()) {
                throw new IllegalStateException("Resolved sources has no file: " + res.getArtifact());
            }
            return file;
        } catch (ArtifactResolutionException e) {
            throw new RuntimeException("Failed to resolve sources for " + artifact, e);
        }
    }

    /**
     * @param coords : expected format is <groupId>:<artifactId>[:<extension>[:<classifier>]]:<version>"
     * @return a JAR file
     * @throws MojoExecutionException
     */
    public File getJarWithMavenCoords(String coords) throws MojoExecutionException {
        return resolveFile(new DefaultArtifact(coords));
    }

    public File getJarWithMavenCoords(String groupId, String artifactId, String version,
                                      String type, String classifier) throws MojoExecutionException {
        return resolveFile(typedArtifact(groupId, artifactId, version, type, classifier,
                repoSession.getArtifactTypeRegistry()));
    }

    static Artifact typedArtifact(String groupId, String artifactId, String version,
                                  String type, String classifier,
                                  ArtifactTypeRegistry registry) {
        String effectiveType = type == null || type.isBlank() ? "jar" : type;
        ArtifactType artifactType = registry.get(effectiveType);
        if (artifactType == null) {
            artifactType = new DefaultArtifactType(effectiveType);
        }
        String effectiveClassifier = classifier == null || classifier.isBlank() ? null : classifier;
        return new DefaultArtifact(groupId, artifactId, effectiveClassifier, null, version, artifactType);
    }

    private File resolveFile(Artifact artifact) throws MojoExecutionException {
        ArtifactRequest request = new ArtifactRequest()
                .setRepositories(remoteRepos)
                .setArtifact(artifact);

        try {
            return repositorySystem.resolveArtifact(repoSession, request).getArtifact().getFile();
        } catch (ArtifactResolutionException e) {
            throw new MojoExecutionException("Failed to find artifact " + artifact, e);
        }
    }

}
