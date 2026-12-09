package org.treblereel.j2cl.plugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the real {@code j2cl:watch} goal, from the installed plugin, on a copy of the {@code src/it/watch-reactor}
 * build: a library and two applications that use it. The modules of that build are never installed.
 */
@EnabledIfSystemProperty(named = "j2cl.integration", matches = "true")
class WatchModeIntegrationTest {

    /** Maven start, dependency resolution and a compilation with a cold cache. */
    private static final Duration START = Duration.ofMinutes(10);
    private static final Duration BUILD = Duration.ofMinutes(3);

    @TempDir
    Path temp;

    @Test
    void rebuildsTheApplicationsOfTheReactorWhenTheirSourcesChange() throws Exception {
        Path project = copyReactor();
        Path greeter = project.resolve("lib/src/main/java/watch/lib/Greeter.java");
        Path secondMain = project.resolve("app2/src/main/java/watch/app2/Main.java");

        try (MavenProcess watch = MavenProcess.watch(project)) {
            // Started from the root, the goal runs once and compiles both applications.
            int ready = watch.await("Watching for changes", 0, START);
            assertEquals(2, count(watch.since(0).subList(0, ready), "Initial compilation complete"));
            assertOutput(project, "watch-app", "lib-greeting-v1", "first-app-v1");
            assertOutput(project, "watch-app2", "lib-greeting-v1", "second-app-v1");
            assertTrue(outputs(project, "watch-app2").anyMatch(file -> file.endsWith("second.js")),
                    "The second application is built with its own plugin configuration");

            // A library is not an application, but its sources are watched: both applications use it.
            int mark = watch.mark();
            replace(greeter, "lib-greeting-v1", "lib-greeting-v2");
            watch.await("Recompilation complete", 2, mark, BUILD);
            assertOutput(project, "watch-app", "lib-greeting-v2");
            assertOutput(project, "watch-app2", "lib-greeting-v2");

            // A change in one application leaves the other alone.
            mark = watch.mark();
            replace(secondMain, "second-app-v1", "second-app-v2");
            int rebuilt = watch.await("Recompilation complete", mark, BUILD);
            List<String> rebuild = watch.since(mark).subList(0, rebuilt - mark);
            assertEquals(1, count(rebuild, "Rebuilding watch-app2"), rebuild::toString);
            assertFalse(rebuild.stream().anyMatch(line -> line.endsWith("Rebuilding watch-app")), rebuild::toString);
            assertOutput(project, "watch-app2", "second-app-v2");

            // A compilation error fails the rebuild of both applications, and watch keeps running.
            mark = watch.mark();
            replace(greeter, "return \"lib-greeting-v2\";", "return missing;");
            int failed = watch.await("Recompilation failed", 2, mark, BUILD);
            assertTrue(watch.since(mark).subList(0, failed - mark).stream()
                    .anyMatch(line -> line.contains("Greeter.java") && line.contains("cannot find symbol")));
            assertOutput(project, "watch-app", "lib-greeting-v2");

            // Fixing the error brings both applications back.
            mark = watch.mark();
            replace(greeter, "return missing;", "return \"lib-greeting-v3\";");
            watch.await("Recompilation complete", 2, mark, BUILD);
            assertOutput(project, "watch-app", "lib-greeting-v3", "first-app-v1");
            assertOutput(project, "watch-app2", "lib-greeting-v3", "second-app-v2");
        }
    }

    @Test
    void watchesOnlyTheApplicationSelectedWithProjectList() throws Exception {
        Path project = copyReactor();

        try (MavenProcess watch = MavenProcess.watch(project, "-pl", "app", "-am")) {
            int ready = watch.await("Watching for changes", 0, START);
            assertEquals(1, count(watch.since(0).subList(0, ready), "Initial compilation complete"));
            assertOutput(project, "watch-app", "lib-greeting-v1");
            assertFalse(Files.exists(project.resolve("app2/target")), "The second application is not in the reactor");

            int mark = watch.mark();
            replace(project.resolve("lib/src/main/java/watch/lib/Greeter.java"), "lib-greeting-v1", "lib-greeting-v2");
            watch.await("Recompilation complete", mark, BUILD);
            assertOutput(project, "watch-app", "lib-greeting-v2");
        }
    }

    @Test
    void failsWhenTheReactorHasNoApplication() throws Exception {
        Path project = copyReactor();

        // The parent and the library: neither declares the plugin in its build plugins.
        try (MavenProcess watch = MavenProcess.watch(project, "-pl", ".,lib")) {
            assertNotEquals(0, watch.awaitExit(START));
            List<String> output = watch.since(0);
            assertTrue(output.stream().anyMatch(line -> line.contains("No J2CL application to watch")),
                    () -> String.join("\n", output));
            assertEquals(0, count(output, "Running initial compilation"));
        }
    }

    private Path copyReactor() throws IOException {
        Path fixture = Path.of(System.getProperty("basedir"), "src/it/watch-reactor");
        // Events are reported under the real path; /var is a link on macOS.
        Path project = temp.toRealPath().resolve("watch-reactor");
        try (Stream<Path> files = Files.walk(fixture)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                Path copy = project.resolve(fixture.relativize(file).toString());
                if (Files.isDirectory(file)) {
                    Files.createDirectories(copy);
                } else if (file.getFileName().toString().equals("pom.xml")) {
                    Files.writeString(copy, Files.readString(file).replace("@plugin.version@", Versions.PLUGIN_VERSION));
                } else {
                    Files.copy(file, copy);
                }
            }
        }
        return project;
    }

    private static void replace(Path file, String text, String replacement) throws IOException {
        String contents = Files.readString(file);
        assertTrue(contents.contains(text), () -> file + " does not contain " + text);
        Files.writeString(file, contents.replace(text, replacement));
    }

    private static long count(List<String> lines, String text) {
        return lines.stream().filter(line -> line.contains(text)).count();
    }

    /** The files the goal published for an application; the build cache of the plugin is not among them. */
    private static Stream<Path> outputs(Path project, String artifactId) throws IOException {
        Path directory = project.resolve(artifactId.equals("watch-app") ? "app" : "app2")
                .resolve("target").resolve(artifactId + "-1.0-SNAPSHOT");
        assertTrue(Files.isDirectory(directory), () -> "No output directory " + directory);
        try (Stream<Path> files = Files.walk(directory)) {
            return files.filter(Files::isRegularFile).toList().stream();
        }
    }

    /** Asserts that each text is in one of the JavaScript bundles published for the application. */
    private static void assertOutput(Path project, String artifactId, String... texts) throws IOException {
        List<Path> bundles = outputs(project, artifactId)
                .filter(file -> file.getFileName().toString().endsWith(".bundle.js")).toList();
        for (String text : texts) {
            boolean found = false;
            for (Path bundle : bundles) {
                found |= Files.readString(bundle).contains(text);
            }
            assertTrue(found, () -> "'" + text + "' is in none of the bundles of " + artifactId + ": " + bundles);
        }
    }
}
