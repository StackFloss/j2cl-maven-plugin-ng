package org.treblereel.j2cl.plugin;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.treblereel.j2cl.plugin.context.BuildContext;
import org.treblereel.j2cl.plugin.log.BuildLog;
import org.treblereel.j2cl.plugin.model.ReactorDependency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WatchChangesTest {

    @Test
    void retainsRepeatedEditOfFileThatTriggeredBuild() throws Exception {
        assertEquals(Set.of("src/A.java"), pendingChanges(List.of("A.java", "A.java"), List.of()));
    }

    @Test
    void retainsRepeatedEditQueuedAtBuildCompletion() throws Exception {
        assertEquals(Set.of("src/A.java"), pendingChanges(List.of(), List.of("A.java")));
    }

    @Test
    void retainsOtherFilesAlongsideRepeatedEdit() throws Exception {
        assertEquals(Set.of("src/A.java", "src/B.java"),
                pendingChanges(List.of("A.java", "B.java"), List.of()));
    }

    @Test
    void unchangedBuildDoesNotScheduleAnotherBuild() throws Exception {
        assertTrue(pendingChanges(List.of(), List.of()).isEmpty());
    }

    @Test
    void waitsForQuietPeriodBeforeBuilding() throws Exception {
        Path source = Path.of("src").toAbsolutePath().normalize();
        BlockingQueue<Path> changes = new LinkedBlockingQueue<>();
        // A write of several files, each well within the quiet period of the one before.
        Thread writer = Thread.ofVirtual().start(() -> {
            try {
                for (int i = 0; i < 5; i++) {
                    Thread.sleep(80);
                    changes.add(source.resolve("File" + i + ".java"));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        Set<String> collected = new LinkedHashSet<>();
        WatchJ2clPluginMojo.collectUntilQuiet(changes, List.of(source), collected);
        writer.join();
        assertEquals(5, collected.size(), collected::toString);
    }

    @Test
    void failsOnceTheBuildEndsWhenWatchingStopped() throws Exception {
        Path source = Path.of("src").toAbsolutePath().normalize();
        BlockingQueue<Path> changes = new LinkedBlockingQueue<>();
        AtomicBoolean built = new AtomicBoolean();
        WatchJ2clPluginMojo mojo = new WatchJ2clPluginMojo() {
            @Override
            void rebuild(ReactorDependency project, BuildContext context, BuildLog log, Set<String> changed) {
                changes.add(ChangeWatcher.STOPPED);
                built.set(awaitEmpty(changes));
            }
        };
        assertThrows(WatchJ2clPluginMojo.WatchStoppedException.class, () -> mojo.rebuildAndMonitor(
                null, null, null, Set.of(source.resolve("A.java").toString()), changes, List.of(source)));
        assertTrue(built.get(), "The running build must finish before watch fails");
    }

    private Set<String> pendingChanges(List<String> duringBuild, List<String> afterBuild) throws Exception {
        Path source = Path.of("src").toAbsolutePath().normalize();
        BlockingQueue<Path> changes = new LinkedBlockingQueue<>();
        AtomicBoolean collectedDuringBuild = new AtomicBoolean();
        WatchJ2clPluginMojo mojo = new WatchJ2clPluginMojo() {
            @Override
            void rebuild(ReactorDependency project, BuildContext context, BuildLog log, Set<String> changed) {
                changes.add(source.getParent().resolve("outside/Other.java"));
                duringBuild.forEach(name -> changes.add(source.resolve(name)));
                // The build ends only after the monitor took these: they are collected while it runs.
                collectedDuringBuild.set(awaitEmpty(changes));
                // Reported as the build ends: the monitor must still collect them.
                afterBuild.forEach(name -> changes.add(source.resolve(name)));
            }
        };
        Set<String> pending = mojo.rebuildAndMonitor(null, null, null,
                Set.of(source.resolve("A.java").toString()), changes, List.of(source));
        assertTrue(collectedDuringBuild.get(), "Changes must be collected while the build runs");
        return pending.stream()
                .map(path -> source.getParent().relativize(Path.of(path)).toString().replace('\\', '/'))
                .collect(Collectors.toSet());
    }

    private static boolean awaitEmpty(BlockingQueue<Path> changes) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!changes.isEmpty()) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }
}
