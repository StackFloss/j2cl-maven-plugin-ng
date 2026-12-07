package org.treblereel.j2cl.plugin.task;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.google.gson.Gson;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.model.Build;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.j2cl.plugin.config.BuildConfig;
import org.treblereel.j2cl.plugin.context.BuildContext;
import org.treblereel.j2cl.plugin.context.ReactorCacheInvalidation;
import org.treblereel.j2cl.plugin.context.SharedCache;
import org.treblereel.j2cl.plugin.log.BuildLog;
import org.treblereel.j2cl.plugin.model.BuildStatus;
import org.treblereel.j2cl.plugin.model.Dependency;
import org.treblereel.j2cl.plugin.model.JarDependency;
import org.treblereel.j2cl.plugin.model.ReactorDependency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SharedCacheTest {
    @TempDir
    Path directory;

    private final List<String> warnings = new ArrayList<>();

    @AfterEach
    void clearTasks() {
        TaskInput.clearCache();
    }

    @Test
    void buildsAJarStageOnceForEveryProjectThatSharesTheCache() throws Exception {
        JarDependency library = jar("library", "original");
        AtomicInteger runs = new AtomicInteger();
        Path first;
        try (BuildContext context = context("first", Map.of(), false)) {
            first = compile(library, context, runs);
        }
        TaskInput.clearCache();
        Path second;
        try (BuildContext context = context("second", Map.of(), false)) {
            second = compile(library, context, runs);
        }
        assertEquals(1, runs.get());
        assertEquals(first, second);
        assertTrue(first.startsWith(shared()));
        assertEquals("compiled", Files.readString(second.resolve("Library.class.txt")));
        assertFalse(Files.exists(directory.resolve("first/j2cl-plugin-cache").resolve(library.key())));
    }

    @Test
    void rebuildsWhenTheJarItsDependenciesOrTheConfigurationChange() throws Exception {
        JarDependency dependency = jar("dependency", "original");
        JarDependency library = jar("library", "original", dependency);
        AtomicInteger runs = new AtomicInteger();
        List<Path> entries = new ArrayList<>();
        Runnable build = () -> {
            TaskInput.clearCache();
            try (BuildContext context = context("project", Map.of(), false)) {
                entries.add(compile(library, context, runs));
            }
        };
        build.run();
        build.run();
        assertEquals(1, runs.get());

        writeJar(jarFile("dependency"), "changed");
        build.run();
        assertEquals(2, runs.get());
        assertNotEquals(entries.get(0), entries.get(2));

        writeJar(jarFile("library"), "changed");
        build.run();
        assertEquals(3, runs.get());

        TaskInput.clearCache();
        try (BuildContext context = context("project", Map.of("option", "value"), false)) {
            compile(library, context, runs);
        }
        assertEquals(4, runs.get());
    }

    @Test
    void keepsReactorModulesAndJarsThatDependOnThemInTheProject() throws Exception {
        ReactorDependency module = module("module");
        JarDependency library = jar("library", "original", module);
        try (BuildContext context = context("project", Map.of(), false)) {
            assertFalse(context.isShared(module));
            assertFalse(context.isShared(library));
            Path output = compile(library, context, new AtomicInteger());
            assertTrue(output.startsWith(directory.resolve("project/j2cl-plugin-cache")));
        }
    }

    @Test
    void sharedJarsDoNotInvalidateTheProject() throws Exception {
        JarDependency library = jar("library", "original");
        ReactorDependency app = module("app", library);
        try (BuildContext context = context("project", Map.of(), false)) {
            Path marker = context.getOutputDirectory().resolve(app.key()).resolve(".success");
            BuildStatus status = new BuildStatus();
            status.setHash(app.getHash());
            status.setOutputTypes(java.util.Set.of(OutputTypes.TRANSPILED_JS));
            Files.createDirectories(marker.getParent());
            Files.writeString(marker, new Gson().toJson(status));
            assertTrue(ReactorCacheInvalidation.invalidate(app, context).isEmpty());
            assertTrue(Files.exists(marker));
        }
    }

    @Test
    void concurrentBuildsOfAnEntryPublishOneCompleteCopy() throws Exception {
        SharedCache cache = new SharedCache(shared(), false, 30, LOG);
        int builds = 8;
        CountDownLatch ready = new CountDownLatch(builds);
        ExecutorService executor = Executors.newFixedThreadPool(builds);
        try {
            List<Future<Path>> results = new ArrayList<>();
            for (int i = 0; i < builds; i++) {
                int build = i;
                results.add(executor.submit(() -> {
                    SharedCache.Entry entry = cache.entry("test-library-1", OutputTypes.BYTECODE, new TreeMap<>(Map.of("k", "v")));
                    Path work = entry.begin();
                    for (int file = 0; file < 50; file++) {
                        Files.writeString(work.resolve(SharedCache.OUTPUT).resolve("File" + file + ".txt"), "content " + file);
                    }
                    Files.writeString(work.resolve(SharedCache.OUTPUT).resolve("builder.txt"), "same size " + build);
                    ready.countDown();
                    ready.await();
                    entry.publish(work, "build " + build);
                    assertTrue(entry.isUsable());
                    return entry.output();
                }));
            }
            Path output = results.get(0).get();
            for (Future<Path> result : results) {
                assertEquals(output, result.get());
            }
            try (Stream<Path> files = Files.list(output)) {
                assertEquals(51, files.count());
            }
            try (Stream<Path> siblings = Files.list(output.getParent().getParent())) {
                assertEquals(1, siblings.count()); // the losers' temporary folders are gone
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void movesADamagedEntryAsideAndRebuildsIt() throws Exception {
        JarDependency library = jar("library", "original");
        AtomicInteger runs = new AtomicInteger();
        Path output;
        try (BuildContext context = context("project", Map.of(), false)) {
            output = compile(library, context, runs);
        }
        Files.writeString(output.resolve("Library.class.txt"), "truncated, and longer than before");

        TaskInput.clearCache();
        try (BuildContext context = context("project", Map.of(), false)) {
            assertEquals(output, compile(library, context, runs));
        }
        assertEquals(2, runs.get());
        assertEquals("compiled", Files.readString(output.resolve("Library.class.txt")));
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("Library.class.txt"), warnings.get(0));
        try (Stream<Path> siblings = Files.list(output.getParent().getParent())) {
            assertTrue(siblings.anyMatch(p -> p.getFileName().toString().startsWith(".bad-")));
        }
    }

    @Test
    void verificationCatchesAChangedByteThatKeepsTheSize() throws Exception {
        JarDependency library = jar("library", "original");
        AtomicInteger runs = new AtomicInteger();
        Path output;
        try (BuildContext context = context("project", Map.of(), false)) {
            output = compile(library, context, runs);
        }
        Files.writeString(output.resolve("Library.class.txt"), "Compiled");

        TaskInput.clearCache();
        try (BuildContext context = context("project", Map.of(), false)) {
            compile(library, context, runs);
        }
        assertEquals(1, runs.get(), "without verification, only names and sizes are checked");

        TaskInput.clearCache();
        try (BuildContext context = context("project", Map.of(), true)) {
            compile(library, context, runs);
        }
        assertEquals(2, runs.get());
        assertEquals("compiled", Files.readString(output.resolve("Library.class.txt")));
    }

    @Test
    void discardsTheTemporaryFolderOfAFailedStage() throws Exception {
        JarDependency library = jar("library", "original");
        try (BuildContext context = context("project", Map.of(), false)) {
            var failure = new TaskInput(library, context, LOG) {
                public OutputTypes getOutputTypes() { return OutputTypes.BYTECODE; }
                public void process() { throw new IllegalStateException("compile error"); }
            }.runTask();
            assertTrue(failure.isCompletedExceptionally() || joinFails(failure));
        }
        try (Stream<Path> files = Files.walk(shared())) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().startsWith(".tmp-")));
        }
    }

    @Test
    void prunesUnusedEntriesAndLeftoversOnly() throws Exception {
        Path dependency = shared().resolve("0.1").resolve("test-library-1");
        Path old = Files.createDirectories(dependency.resolve("bytecode-old"));
        Path recent = Files.createDirectories(dependency.resolve("bytecode-recent"));
        Path oldLeftover = Files.createDirectories(dependency.resolve(".tmp-bytecode-a"));
        Path newLeftover = Files.createDirectories(dependency.resolve(".tmp-bytecode-b"));
        Path oldBad = Files.createDirectories(dependency.resolve(".bad-bytecode-c"));
        Instant now = Instant.now();
        Files.setLastModifiedTime(old, FileTime.from(now.minus(Duration.ofDays(31))));
        Files.setLastModifiedTime(recent, FileTime.from(now.minus(Duration.ofDays(29))));
        Files.setLastModifiedTime(oldLeftover, FileTime.from(now.minus(Duration.ofDays(2))));
        Files.setLastModifiedTime(oldBad, FileTime.from(now.minus(Duration.ofDays(2))));

        new SharedCache(shared(), false, 30, LOG).prune();

        assertFalse(Files.exists(old));
        assertTrue(Files.exists(recent));
        assertFalse(Files.exists(oldLeftover));
        assertTrue(Files.exists(newLeftover));
        assertFalse(Files.exists(oldBad));
        try (Stream<Path> siblings = Files.list(dependency)) {
            assertEquals(2, siblings.count());
        }
    }

    private static boolean joinFails(java.util.concurrent.CompletableFuture<Path> future) {
        try {
            future.join();
            return false;
        } catch (RuntimeException e) {
            return true;
        }
    }

    /** Runs a bytecode stage for a jar that writes one file, counting how often it really runs. */
    private Path compile(JarDependency library, BuildContext context, AtomicInteger runs) {
        return new TaskInput(library, context, LOG) {
            public OutputTypes getOutputTypes() { return OutputTypes.BYTECODE; }
            public void process() {
                runs.incrementAndGet();
                try {
                    Files.writeString(outputPath().resolve("Library.class.txt"), "compiled");
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
        }.runTask().join();
    }

    private Path shared() {
        return directory.resolve("shared");
    }

    private Path jarFile(String name) {
        return directory.resolve(name + ".jar");
    }

    private JarDependency jar(String name, String value, Dependency... dependencies) throws IOException {
        Path jar = jarFile(name);
        writeJar(jar, value);
        var artifact = new DefaultArtifact("test", name, "1", "compile", "jar", null, new DefaultArtifactHandler("jar"));
        artifact.setFile(jar.toFile());
        List<Dependency> children = List.of(dependencies);
        return new JarDependency(artifact, null) {
            public Collection<Dependency> getDependencies() { return children; }
        };
    }

    private void writeJar(Path jar, String value) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry("Source.java"));
            zip.write(value.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        // Distinct modification times, so the hash of a rewritten jar isn't taken from the per-build memo
        Files.setLastModifiedTime(jar, FileTime.from(Instant.now().plusSeconds(jarWrites++)));
    }

    private int jarWrites;

    private ReactorDependency module(String key, Dependency... dependencies) throws IOException {
        Path sources = Files.createDirectories(directory.resolve("sources").resolve(key));
        Files.writeString(sources.resolve("Source.java"), key);
        List<Dependency> children = List.of(dependencies);
        return new ReactorDependency(null, null) {
            public String key() { return key; }
            public List<Path> getHashPaths() { return List.of(sources); }
            public Collection<Dependency> getDependencies() { return children; }
        };
    }

    private BuildContext context(String project, Map<String, String> processorArguments, boolean verify) {
        MavenProject mavenProject = new MavenProject();
        Build build = new Build();
        build.setDirectory(directory.resolve(project).toString());
        mavenProject.setBuild(build);
        BuildConfig config = new BuildConfig(List.of(), List.of(), null, "app.js", directory.resolve("web").toString(),
                "SIMPLE_OPTIMIZATIONS", Map.of(), false, null, false, "ECMASCRIPT_2017", true, "BROWSER",
                processorArguments);
        BuildContext context = new BuildContext(mavenProject, config, null, null);
        context.setSharedCache(new SharedCache(shared(), verify, 30, LOG));
        return context;
    }

    private final BuildLog LOG = new BuildLog() {
        public void debug(String message) { }
        public void info(String message) { }
        public void warn(String message) { warnings.add(message); }
        public void warn(String message, Throwable cause) { warnings.add(message); }
        public void warn(Throwable cause) { }
        public void error(String message) { }
        public void error(String message, Throwable cause) { }
        public void error(Throwable cause) { }
    };
}
