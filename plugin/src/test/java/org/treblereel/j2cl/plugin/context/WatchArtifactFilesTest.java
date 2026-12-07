package org.treblereel.j2cl.plugin.context;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.model.Build;
import org.apache.maven.project.MavenProject;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class WatchArtifactFilesTest {
    @TempDir
    Path directory;

    @Test
    void resolvesExternalArtifactsAndUsesBuildOutputOfReactorModules() throws Exception {
        MavenProject packaged = project("packaged");
        Files.writeString(Path.of(packaged.getBuild().getDirectory(), "packaged-1.0-SNAPSHOT.jar"), "jar");
        MavenProject compiled = project("compiled");
        Files.createDirectories(Path.of(compiled.getBuild().getOutputDirectory()));
        MavenProject unbuilt = project("unbuilt");

        Artifact external = artifact("org.example", "external", "2.0", "compile");
        Artifact packagedDep = artifact("test", "packaged", "1.0-20261204.104816-16", "compile");
        Artifact compiledDep = artifact("test", "compiled", "1.0-SNAPSHOT", "provided");
        Artifact unbuiltDep = artifact("test", "unbuilt", "1.0-SNAPSHOT", "provided");
        Artifact directExternal = artifact("org.example", "external", "2.0", "compile");
        MavenProject app = project("app");
        app.setArtifacts(new LinkedHashSet<>(List.of(external, packagedDep, compiledDep, unbuiltDep)));
        app.setDependencyArtifacts(new LinkedHashSet<>(List.of(directExternal)));

        File resolved = Files.writeString(directory.resolve("external-2.0.jar"), "x").toFile();
        List<ArtifactRequest> requests = new ArrayList<>();
        Set<String> unbuiltModules = WatchArtifactFiles.resolve(List.of(app),
                List.of(app, packaged, compiled, unbuilt), batch -> {
                    requests.addAll(batch);
                    return batch.stream().map(request -> new ArtifactResult(request)
                            .setArtifact(request.getArtifact().setFile(resolved))).toList();
                });

        assertEquals(1, requests.size(), "Only the external artifact is resolved, once");
        assertEquals("external", requests.get(0).getArtifact().getArtifactId());
        assertEquals(resolved, external.getFile());
        assertEquals(resolved, directExternal.getFile());
        assertEquals(new File(packaged.getBuild().getDirectory(), "packaged-1.0-SNAPSHOT.jar"), packagedDep.getFile());
        assertEquals(new File(compiled.getBuild().getOutputDirectory()), compiledDep.getFile());
        assertNull(unbuiltDep.getFile());
        assertEquals(Set.of("unbuilt"), unbuiltModules);
    }

    @Test
    void keepsFilesMavenAlreadySet() throws Exception {
        File existing = Files.writeString(directory.resolve("existing.jar"), "x").toFile();
        Artifact artifact = artifact("org.example", "existing", "1", "compile");
        artifact.setFile(existing);
        MavenProject app = project("app");
        app.setArtifacts(Set.of(artifact));

        WatchArtifactFiles.resolve(List.of(app), List.of(app), batch -> {
            throw new AssertionError("Nothing to resolve");
        });

        assertEquals(existing, artifact.getFile());
    }

    private MavenProject project(String artifactId) throws Exception {
        Path base = Files.createDirectories(directory.resolve(artifactId));
        MavenProject project = new MavenProject();
        project.setGroupId("test");
        project.setArtifactId(artifactId);
        project.setVersion("1.0-SNAPSHOT");
        Build build = new Build();
        build.setDirectory(Files.createDirectories(base.resolve("target")).toString());
        build.setOutputDirectory(base.resolve("target/classes").toString());
        build.setTestOutputDirectory(base.resolve("target/test-classes").toString());
        build.setFinalName(artifactId + "-1.0-SNAPSHOT");
        project.setBuild(build);
        project.setArtifacts(Set.of());
        return project;
    }

    private static Artifact artifact(String groupId, String artifactId, String version, String scope) {
        return new DefaultArtifact(groupId, artifactId, version, scope, "jar", null, new DefaultArtifactHandler("jar"));
    }
}
