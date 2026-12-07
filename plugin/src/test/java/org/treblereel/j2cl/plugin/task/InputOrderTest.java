package org.treblereel.j2cl.plugin.task;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.apache.maven.model.Build;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.j2cl.plugin.config.BuildConfig;
import org.treblereel.j2cl.plugin.context.BuildContext;
import org.treblereel.j2cl.plugin.log.BuildLog;
import org.treblereel.j2cl.plugin.model.ReactorDependency;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Closure keeps the order of inputs it doesn't need to reorder, so the order the plugin gives them in decides the
 * optimized output byte for byte. It must not depend on the file system's listing order or on where the build is.
 */
class InputOrderTest {
    @TempDir
    Path directory;

    @AfterEach
    void clearTasks() {
        TaskInput.clearCache();
    }

    @Test
    void filesAreSortedByRelativePathWithinEachOutput() throws Exception {
        Path first = Files.createDirectories(directory.resolve("first"));
        Path second = Files.createDirectories(directory.resolve("second"));
        for (String name : List.of("z.js", "b/y.js", "a.js", "b/a.js", "m/n/o.js")) {
            Path file = first.resolve(name);
            Files.createDirectories(file.getParent());
            Files.writeString(file, name);
        }
        Files.writeString(second.resolve("c.js"), "");
        Files.writeString(second.resolve("a.js"), "");

        List<String> files = new TaskOutput(List.of(second, first)).files().stream()
                .map(e -> directory.relativize(e.getAbsolutePath()).toString().replace('\\', '/'))
                .toList();

        assertEquals(List.of("second/a.js", "second/c.js",
                "first/a.js", "first/b/a.js", "first/b/y.js", "first/m/n/o.js", "first/z.js"), files);
    }

    @Test
    void inputsKeepTheirOrderWhateverTheBuildDirectoriesAreCalled() throws Exception {
        MavenProject project = new MavenProject();
        project.setFile(directory.resolve("pom.xml").toFile());
        project.setGroupId("test");
        project.setArtifactId("app");
        project.setVersion("1");
        Build build = new Build();
        build.setDirectory(directory.resolve("target").toString());
        project.setBuild(build);
        BuildConfig config = new BuildConfig(List.of(), List.of(), null, "app.js", directory.resolve("web").toString(),
                "ADVANCED", Map.of(), false, null, false, "ECMASCRIPT_2017", true, "BROWSER", Map.of());
        try (BuildContext context = new BuildContext(project, config, null, null)) {
            ClosureTask task = new ClosureTask(new ReactorDependency(project, null), context, LOG);
            // Enough folders that a hash map's order would differ from the given one.
            List<String> folders = new ArrayList<>();
            List<FileEntry> inputs = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                Path folder = directory.resolve("out-" + Integer.toHexString(i * 7919));
                folders.add(folder.toString());
                inputs.add(new FileEntry(Path.of("A.js"), folder.resolve("A.js"), folder));
                inputs.add(new FileEntry(Path.of("B.js"), folder.resolve("B.js"), folder));
            }

            Map<String, List<String>> grouped = task.mapFromInputs(inputs);

            assertEquals(folders, List.copyOf(grouped.keySet()));
            assertEquals(List.of(Path.of(folders.get(3), "A.js").toString(), Path.of(folders.get(3), "B.js").toString()),
                    grouped.get(folders.get(3)));
        }
    }

    private static final BuildLog LOG = (BuildLog) Proxy.newProxyInstance(BuildLog.class.getClassLoader(),
            new Class<?>[]{BuildLog.class}, (proxy, method, args) -> null);
}
