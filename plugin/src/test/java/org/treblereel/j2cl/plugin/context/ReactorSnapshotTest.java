package org.treblereel.j2cl.plugin.context;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.DefaultMavenExecutionResult;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.project.MavenProject;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.junit.jupiter.api.Test;
import org.treblereel.j2cl.plugin.model.ReactorDependency;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A goal run without a lifecycle phase (e.g. {@code mvn j2cl:watch}) builds no reactor module, so Maven may resolve
 * a module to a published snapshot whose version is timestamped. It is still the reactor module.
 */
class ReactorSnapshotTest {

    @Test
    void timestampedSnapshotOfReactorModuleIsTheReactorModule() {
        MavenProject app = project("app");
        MavenProject core = project("core");
        ArtifactResolver resolver = resolver(app, core);

        DefaultArtifact published = artifact("core", "1.0-20261204.104816-16");

        assertTrue(resolver.isInReactor(published));
        ReactorDependency dependency = assertInstanceOf(ReactorDependency.class, resolver.toDependency(published));
        assertSame(core, dependency.getMavenProject());
    }

    @Test
    void otherVersionsAreNotTheReactorModule() {
        ArtifactResolver resolver = resolver(project("app"), project("core"));

        assertFalse(resolver.isInReactor(artifact("core", "0.9")));
        assertFalse(resolver.isInReactor(artifact("core", "0.9-20261204.104816-16")));
    }

    private static ArtifactResolver resolver(MavenProject app, MavenProject... others) {
        MavenSession session = new MavenSession(null, new DefaultRepositorySystemSession(),
                new DefaultMavenExecutionRequest(), new DefaultMavenExecutionResult());
        List<MavenProject> projects = new java.util.ArrayList<>(List.of(app));
        projects.addAll(List.of(others));
        session.setAllProjects(projects);
        return new ArtifactResolver(app, null, List.of(), null, session, null, Map.of(), null);
    }

    private static DefaultArtifact artifact(String artifactId, String version) {
        return new DefaultArtifact("test", artifactId, version, "compile", "jar", null,
                new DefaultArtifactHandler("jar"));
    }

    private static MavenProject project(String artifactId) {
        MavenProject project = new MavenProject();
        project.setGroupId("test");
        project.setArtifactId(artifactId);
        project.setVersion("1.0-SNAPSHOT");
        project.setPackaging("jar");
        project.setArtifacts(Set.of());
        project.setDependencyArtifacts(Set.of());
        return project;
    }
}
