package org.treblereel.j2cl.plugin;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;

import io.methvin.watcher.DirectoryChangeEvent;
import io.methvin.watcher.DirectoryChangeListener;
import io.methvin.watcher.DirectoryWatcher;
import io.methvin.watcher.hashing.FileHasher;
import io.methvin.watchservice.MacOSXListeningWatchService;

import static java.nio.file.StandardWatchEventKinds.ENTRY_CREATE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_DELETE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY;
import static java.nio.file.StandardWatchEventKinds.OVERFLOW;

/**
 * Puts the paths that change under the watched roots on a queue.
 * <p>
 * Directory roots are watched recursively by {@link DirectoryWatcher}, which uses FSEvents on macOS instead of the
 * JDK's polling watch service; new packages inside them are watched as they appear. A file root (a POM, a filter
 * file, a resource jar) is watched through the JDK watch service on its directory alone, so that the module
 * directory, with its {@code target} and {@code node_modules}, is never watched recursively.
 * <p>
 * Only roots that exist when the watcher starts are watched. A directory root that is deleted afterwards is no
 * longer watched, even when it is created again; this is reported as a warning. When watching ends for any other
 * reason than {@link #close()}, the reason is reported as a warning and {@link #STOPPED} is queued.
 */
final class ChangeWatcher implements AutoCloseable {

    /** Queued, and compared by identity, when watching has stopped: no further change will be reported. */
    static final Path STOPPED = Path.of("j2cl-watch-stopped").toAbsolutePath();

    /** Creates the watch service to try first; when it fails to load, the JDK watch service is used. */
    interface ServiceFactory {
        /** Returns the service, or {@code null} for the JDK watch service. */
        WatchService create() throws IOException;
    }

    /** FSEvents on macOS, where the JDK watch service polls; the JDK watch service elsewhere. */
    static final ServiceFactory OS_DEFAULT = () -> {
        if (!System.getProperty("os.name", "").toLowerCase().contains("mac")) {
            return null;
        }
        return new MacOSXListeningWatchService(new MacOSXListeningWatchService.Config() {
            @Override
            public double latency() {
                // Seconds FSEvents holds back the events that follow one it has just delivered. It must stay
                // well under the quiet period watch waits for before building, or a long write looks finished.
                return 0.05;
            }

            @Override
            public FileHasher fileHasher() {
                // No hashing: it would read every file under the roots at start and again on each event.
                return null;
            }
        });
    };

    private static final Object NO_FILE_KEY = new Object();
    /** How long after the start an event can still be about a write made before it. */
    private static final Duration STALE_EVENT_WINDOW = Duration.ofSeconds(2);

    private final BlockingQueue<Path> changes = new LinkedBlockingQueue<>();
    private final Consumer<String> warn;
    private final Instant started = Instant.now();
    /** The watched directory roots with their file keys, which tell a root from a directory created in its place. */
    private final Map<Path, Object> directoryRoots = new ConcurrentHashMap<>();
    private volatile boolean closed;
    /** Whether the directory service delivers events about writes made before it started, as FSEvents does. */
    private volatile boolean reportsEarlierWrites;
    private DirectoryWatcher directoryWatcher;
    private WatchService fileWatcher;

    private ChangeWatcher(Collection<Path> roots, Consumer<String> warn, ServiceFactory factory) throws IOException {
        this.warn = warn;
        List<Path> directories = roots.stream().filter(Files::isDirectory).toList();
        Set<Path> files = new LinkedHashSet<>();
        roots.stream().filter(Files::isRegularFile).filter(file -> file.getParent() != null).forEach(files::add);
        try {
            if (!directories.isEmpty()) {
                for (Path directory : directories) {
                    directoryRoots.put(directory, Objects.requireNonNullElse(fileKey(directory), NO_FILE_KEY));
                }
                directoryWatcher = startDirectoryWatcher(directories, factory);
            }
            if (!files.isEmpty()) {
                fileWatcher = startFileWatcher(files);
            }
        } catch (Throwable e) {
            close();
            throw e;
        }
    }

    /**
     * Starts watching the roots that exist; the given paths must be absolute and normalized. {@code warn} is told
     * about everything that makes the watcher miss changes.
     */
    static ChangeWatcher start(Collection<Path> roots, Consumer<String> warn) throws IOException {
        return start(roots, warn, OS_DEFAULT);
    }

    static ChangeWatcher start(Collection<Path> roots, Consumer<String> warn, ServiceFactory factory)
            throws IOException {
        return new ChangeWatcher(roots, warn, factory);
    }

    /**
     * The changed paths, in the order they were reported; a path may be reported more than once. The last element
     * is {@link #STOPPED} when watching ended without {@link #close()}.
     */
    BlockingQueue<Path> changes() {
        return changes;
    }

    private DirectoryWatcher startDirectoryWatcher(List<Path> directories, ServiceFactory factory)
            throws IOException {
        try {
            return startDirectoryWatcher(directories, factory.create());
        } catch (LinkageError | IllegalCallerException e) {
            // JNA could not load its native library, or the JVM refused native access.
            warn.accept("Native file events are unavailable (" + e + "); polling for changes instead.");
            return startDirectoryWatcher(directories, (WatchService) null);
        }
    }

    private DirectoryWatcher startDirectoryWatcher(List<Path> directories, WatchService service)
            throws IOException {
        reportsEarlierWrites = service instanceof MacOSXListeningWatchService;
        DirectoryWatcher watcher = DirectoryWatcher.builder()
                .paths(directories)
                // Hashing would read every file under the roots at start and again on each event.
                .fileHashing(false)
                .watchService(service != null ? service : FileSystems.getDefault().newWatchService())
                .listener(new DirectoryChangeListener() {
                    @Override
                    public void onEvent(DirectoryChangeEvent event) {
                        if (!isStale(event)) {
                            changes.add(changedPath(event));
                        }
                    }

                    @Override
                    public void onIdle(int count) {
                        // Only macOS reports a deleted root as an event, so look after every batch.
                        reportLostRoots();
                    }

                    @Override
                    public void onException(Exception e) {
                        warn.accept("File watcher error, some changes may be missed: " + e);
                    }
                })
                .build();
        CompletableFuture<Void> loop = watcher.watchAsync(task ->
                Thread.ofPlatform().daemon().name("j2cl-watch-directories").start(task));
        // Registration happens before watchAsync returns; a failure there completes the future at once.
        if (loop.isCompletedExceptionally()) {
            Throwable cause;
            try {
                loop.join();
                return watcher;
            } catch (CompletionException e) {
                cause = e.getCause();
            }
            watcher.close();
            if (cause instanceof UncheckedIOException unchecked) throw unchecked.getCause();
            if (cause instanceof IOException io) throw io;
            if (cause instanceof Error error) throw error;
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw new IOException(cause);
        }
        // The loop ends by itself once no watched directory is left.
        loop.whenComplete((ignored, failure) -> {
            reportLostRoots();
            stopped(failure == null ? "no watched directory is left" : failure.toString());
        });
        return watcher;
    }

    /** Returns the path to rebuild for an event; an overflow names no file, so it is the root of its module. */
    static Path changedPath(DirectoryChangeEvent event) {
        Path path = event.eventType() == DirectoryChangeEvent.EventType.OVERFLOW || event.path() == null
                ? event.rootPath() : event.path();
        return path.toAbsolutePath().normalize();
    }

    /**
     * FSEvents also delivers, right after a stream starts, the events of writes made shortly before it; they
     * would rebuild what the initial compilation has just read. Such an event names a file that was last
     * modified before watching started.
     * <p>
     * Other services never report earlier writes, so none of their events is stale. Checking them anyway would
     * drop real edits: Linux sets modification times from a clock that lags {@link Instant#now()} by up to a
     * tick, so a file written right after the start can look older than the start.
     */
    boolean isStale(DirectoryChangeEvent event) {
        if (!reportsEarlierWrites || event.eventType() != DirectoryChangeEvent.EventType.CREATE
                && event.eventType() != DirectoryChangeEvent.EventType.MODIFY || event.path() == null
                || Instant.now().isAfter(started.plus(STALE_EVENT_WINDOW))) {
            return false;
        }
        FileTime modified = lastModified(event.path());
        return modified != null && modified.toInstant().isBefore(started);
    }

    private void reportLostRoots() {
        if (closed) return;
        for (Map.Entry<Path, Object> root : directoryRoots.entrySet()) {
            Object key = fileKey(root.getKey());
            boolean replaced = key != null && root.getValue() != NO_FILE_KEY && !key.equals(root.getValue());
            if ((!Files.isDirectory(root.getKey()) || replaced) && directoryRoots.remove(root.getKey()) != null) {
                warn.accept("Watched directory " + root.getKey() + " was deleted; changes in it are no longer"
                        + " picked up. Restart watch.");
            }
        }
    }

    private static Object fileKey(Path directory) {
        try {
            return Files.readAttributes(directory, BasicFileAttributes.class).fileKey();
        } catch (IOException e) {
            return null;
        }
    }

    private void stopped(String reason) {
        if (closed) return;
        warn.accept("File watching stopped: " + reason + ".");
        changes.add(STOPPED);
    }

    private WatchService startFileWatcher(Set<Path> files) throws IOException {
        WatchService watcher = FileSystems.getDefault().newWatchService();
        // Read by the watching thread only, once it is started.
        Map<Path, FileTime> modified = new HashMap<>();
        try {
            for (Path file : files) {
                if (modified.keySet().stream().noneMatch(other -> file.getParent().equals(other.getParent()))) {
                    file.getParent().register(watcher, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE);
                }
                modified.put(file, lastModified(file));
            }
        } catch (IOException | RuntimeException e) {
            watcher.close();
            throw e;
        }
        Thread.ofPlatform().daemon().name("j2cl-watch-files").start(() -> watchFiles(watcher, modified));
        return watcher;
    }

    private void watchFiles(WatchService watcher, Map<Path, FileTime> modified) {
        try {
            while (true) {
                WatchKey key = watcher.take();
                Path directory = (Path) key.watchable();
                for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == OVERFLOW) {
                        // Events were dropped: find the watched files of this directory that did change.
                        for (Map.Entry<Path, FileTime> file : modified.entrySet()) {
                            FileTime now = lastModified(file.getKey());
                            if (directory.equals(file.getKey().getParent()) && !Objects.equals(now, file.getValue())) {
                                file.setValue(now);
                                changes.add(file.getKey());
                            }
                        }
                        continue;
                    }
                    Path child = directory.resolve((Path) event.context());
                    // The directory holds other files too (target, sources of the module): keep the roots only.
                    if (modified.containsKey(child)) {
                        modified.put(child, lastModified(child));
                        changes.add(child);
                    }
                }
                if (!key.reset() && !closed) {
                    warn.accept("Directory " + directory + " was deleted; changes to the watched files in it are"
                            + " no longer picked up. Restart watch.");
                }
            }
        } catch (InterruptedException | ClosedWatchServiceException e) {
            stopped("the file watch service was closed");
        } catch (RuntimeException e) {
            stopped(e.toString());
        }
    }

    private static FileTime lastModified(Path file) {
        try {
            return Files.getLastModifiedTime(file);
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public void close() throws IOException {
        closed = true;
        try {
            if (directoryWatcher != null) directoryWatcher.close();
        } finally {
            if (fileWatcher != null) fileWatcher.close();
        }
    }
}
