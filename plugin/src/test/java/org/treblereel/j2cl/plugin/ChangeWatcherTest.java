package org.treblereel.j2cl.plugin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import io.methvin.watcher.DirectoryChangeEvent;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class ChangeWatcherTest {

    @TempDir
    Path temp;

    private final List<String> warnings = new CopyOnWriteArrayList<>();

    /** The native service of the OS, and the JDK service that watch falls back to. */
    static Stream<Named<ChangeWatcher.ServiceFactory>> services() {
        return Stream.of(Named.of("OS default", ChangeWatcher.OS_DEFAULT), Named.of("JDK", () -> null));
    }

    @ParameterizedTest
    @MethodSource("services")
    void reportsChangesUnderDirectoryRootsAndToFileRootsOnly(ChangeWatcher.ServiceFactory service) throws Exception {
        Path module = temp.toRealPath().resolve("module");
        Path sources = Files.createDirectories(module.resolve("src/main/java/app"));
        Path root = module.resolve("src/main/java");
        Path pom = Files.writeString(module.resolve("pom.xml"), "<project/>");
        Path existing = Files.writeString(sources.resolve("App.java"), "class App {}");
        Path removed = Files.writeString(sources.resolve("Removed.java"), "class Removed {}");
        Path missing = module.resolve("src/main/resources");
        Path target = Files.createDirectories(module.resolve("target"));
        BlockingQueue<Path> changes;

        try (ChangeWatcher watcher = ChangeWatcher.start(List.of(root, pom, missing), warnings::add, service)) {
            changes = watcher.changes();

            Files.writeString(existing, "class App { int edited; }");
            awaitChange(changes, existing);

            // A new package inside a watched root.
            Path added = Files.createDirectories(sources.resolve("feature"));
            Path addedFile = Files.writeString(added.resolve("Feature.java"), "class Feature {}");
            awaitChange(changes, addedFile);

            Files.delete(removed);
            awaitChange(changes, removed);

            Files.writeString(pom, "<project><!-- edited --></project>");
            awaitChange(changes, pom);

            // Siblings of a watched file, and roots that did not exist at start, are not watched.
            Files.writeString(target.resolve("out.js"), "x");
            Files.writeString(module.resolve("README.md"), "x");
            Files.createDirectories(missing);
            Files.writeString(missing.resolve("index.html"), "x");
            Thread.sleep(3_000);
            Set<Path> reported = new HashSet<>();
            changes.drainTo(reported);
            assertFalse(reported.stream().anyMatch(path -> path.startsWith(target)
                    || path.startsWith(missing) || path.equals(module.resolve("README.md"))), reported::toString);
        }
        // Closing is not a failure of the watcher.
        Thread.sleep(300);
        assertFalse(changes.contains(ChangeWatcher.STOPPED));
        assertEquals(List.of(), warnings);
    }

    @Test
    void fallsBackToJdkServiceWhenNativeServiceCannotLoad() throws Exception {
        Path root = Files.createDirectories(temp.toRealPath().resolve("src"));
        Path file = Files.writeString(root.resolve("App.java"), "class App {}");

        try (ChangeWatcher watcher = ChangeWatcher.start(List.of(root), warnings::add, () -> {
            throw new UnsatisfiedLinkError("no native library");
        })) {
            assertEquals(1, warnings.size(), warnings::toString);
            assertTrue(warnings.get(0).startsWith("Native file events are unavailable"), warnings::toString);

            Files.writeString(file, "class App { int edited; }");
            awaitChange(watcher.changes(), file);
        }
    }

    @Test
    void warnsAboutDeletedRootAndStopsWhenNoneIsLeft() throws Exception {
        Path generated = Files.createDirectories(temp.toRealPath().resolve("generated"));
        Path sources = Files.createDirectories(temp.toRealPath().resolve("src"));
        Path generatedFile = Files.writeString(generated.resolve("Generated.java"), "class Generated {}");
        Path sourceFile = Files.writeString(sources.resolve("App.java"), "class App {}");

        try (ChangeWatcher watcher = ChangeWatcher.start(List.of(generated, sources), warnings::add)) {
            BlockingQueue<Path> changes = watcher.changes();

            Files.delete(generatedFile);
            Files.delete(generated);
            awaitWarning("Watched directory " + generated + " was deleted");
            assertFalse(changes.contains(ChangeWatcher.STOPPED), "The other root is still watched");

            Files.writeString(sourceFile, "class App { int edited; }");
            awaitChange(changes, sourceFile);

            Files.delete(sourceFile);
            Files.delete(sources);
            awaitChange(changes, ChangeWatcher.STOPPED);
            awaitWarning("Watched directory " + sources + " was deleted");
            awaitWarning("File watching stopped");
        }
    }

    /** Only FSEvents delivers events about writes made before it started. */
    @Test
    @EnabledOnOs(OS.MAC)
    void ignoresEventsAboutWritesMadeBeforeTheStart() throws Exception {
        Path root = Files.createDirectories(temp.toRealPath().resolve("src"));
        Path written = Files.writeString(root.resolve("Before.java"), "class Before {}");
        Files.setLastModifiedTime(written, FileTime.from(Instant.now().minusSeconds(1)));

        try (ChangeWatcher watcher = ChangeWatcher.start(List.of(root), warnings::add, ChangeWatcher.OS_DEFAULT)) {
            DirectoryChangeEvent modified = new DirectoryChangeEvent(
                    DirectoryChangeEvent.EventType.MODIFY, false, written, null, 1, root);
            assertTrue(watcher.isStale(modified), "Written before the start");

            Files.writeString(written, "class Before { int edited; }");
            assertFalse(watcher.isStale(modified), "Written after the start");
            assertFalse(watcher.isStale(new DirectoryChangeEvent(
                    DirectoryChangeEvent.EventType.DELETE, false, root.resolve("Gone.java"), null, 1, root)));
        }
    }

    /**
     * Linux sets modification times from a clock that lags the one {@link Instant#now()} reads by up to a tick, so
     * a file written right after the start can look older than the start. Services other than FSEvents never report
     * earlier writes, so nothing they report is filtered.
     */
    @Test
    void keepsEveryEventOfOtherServices() throws Exception {
        Path root = Files.createDirectories(temp.toRealPath().resolve("src"));
        Path written = Files.writeString(root.resolve("Edited.java"), "class Edited {}");

        try (ChangeWatcher watcher = ChangeWatcher.start(List.of(root), warnings::add, () -> null)) {
            Files.setLastModifiedTime(written, FileTime.from(Instant.now().minusSeconds(1)));
            assertFalse(watcher.isStale(new DirectoryChangeEvent(
                    DirectoryChangeEvent.EventType.MODIFY, false, written, null, 1, root)));
        }
    }

    @Test
    void overflowIsReportedAsItsRoot() {
        Path root = temp.resolve("src").toAbsolutePath().normalize();
        assertEquals(root, ChangeWatcher.changedPath(new DirectoryChangeEvent(
                DirectoryChangeEvent.EventType.OVERFLOW, false, null, null, 1, root)));
    }

    private void awaitWarning(String start) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (warnings.stream().anyMatch(warning -> warning.startsWith(start))) {
                return;
            }
            Thread.sleep(50);
        }
        fail("No warning starting with '" + start + "'; got " + warnings);
    }

    private static void awaitChange(BlockingQueue<Path> changes, Path expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Set<Path> seen = new HashSet<>();
        while (System.nanoTime() < deadline) {
            Path changed = changes.poll(100, TimeUnit.MILLISECONDS);
            if (changed == null) continue;
            if (changed == expected || changed.equals(expected)) {
                return;
            }
            seen.add(changed);
        }
        fail("No change reported for " + expected + "; saw " + seen);
    }
}
