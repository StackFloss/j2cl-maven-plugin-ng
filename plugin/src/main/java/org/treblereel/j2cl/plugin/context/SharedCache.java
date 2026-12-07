package org.treblereel.j2cl.plugin.context;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Stream;

import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import org.treblereel.j2cl.plugin.Versions;
import org.treblereel.j2cl.plugin.log.BuildLog;
import org.treblereel.j2cl.plugin.task.OutputTypes;

import static org.treblereel.j2cl.plugin.utils.FileUtils.deleteDirectoryRecursive;

/**
 * Stage outputs shared by every build that names the same folder ({@code sharedCacheDir}): other checkouts of a
 * project, other projects, builds running at the same time. Only stages of jar dependencies whose own dependencies are
 * all jars are shared ({@link BuildContext#isShared}); a project's own modules stay in its build directory.
 *
 * <p>An entry is immutable and named by a hash of everything its stage reads: the stage, the jar, the build
 * configuration and the jars it compiles against. A build that needs a missing entry writes it into a temporary folder
 * beside it and moves that folder into place atomically, so an entry that exists is complete. If two builds write the
 * same entry, the first move wins and the other discards its copy. Nothing rewrites an entry, so builds need no locks.
 *
 * <p>Layout: {@code <dir>/<plugin version>/<dependency>/<stage>-<key>/}, holding the stage's output in {@code out/} and
 * {@code entry.json}: the key's inputs, who built it and when, and each output file's size and SHA-256. Every use
 * checks the files' names and sizes against it ({@code sharedCacheVerify} also checks their hashes); an entry that
 * doesn't match is moved aside ({@code .bad-*}) and rebuilt. Entries unused for {@code sharedCacheMaxAgeDays}, and
 * leftovers of interrupted builds, are deleted at most once a day.
 */
public final class SharedCache {

    /** The folder of an entry that holds the stage's output. */
    public static final String OUTPUT = "out";
    static final String MANIFEST = "entry.json";
    private static final String TEMPORARY = ".tmp-";
    private static final String QUARANTINED = ".bad-";
    private static final String EXPIRED = ".old-";
    private static final String LAST_PRUNE = ".last-prune";
    private static final Duration LEFTOVER_AGE = Duration.ofDays(1);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final Path root;
    private final boolean verify;
    private final int maxAgeDays;
    private final BuildLog log;

    public SharedCache(Path root, boolean verify, int maxAgeDays, BuildLog log) {
        this.root = root.toAbsolutePath().normalize();
        this.verify = verify;
        this.maxAgeDays = maxAgeDays;
        this.log = log;
    }

    public Path root() {
        return root;
    }

    /** The entry for a stage of a dependency, given everything the stage's output depends on. */
    public Entry entry(String dependencyKey, OutputTypes stage, SortedMap<String, Object> key) {
        String keyJson = new Gson().toJson(key);
        String name = stage.getName() + "-" + Hashing.sha256().hashString(keyJson, StandardCharsets.UTF_8).toString().substring(0, 32);
        return new Entry(root.resolve(Versions.PLUGIN_VERSION).resolve(dependencyKey).resolve(name), stage, key);
    }

    /**
     * Deletes entries unused for {@code maxAgeDays} and the leftovers of interrupted builds and of entries moved aside,
     * at most once a day. Expired entries are first moved aside, so a build that starts using one at that moment fails
     * once instead of reading a half-deleted folder.
     */
    public void prune() {
        Path marker = root.resolve(LAST_PRUNE);
        Instant now = Instant.now();
        try {
            if (Files.isRegularFile(marker)
                    && Files.getLastModifiedTime(marker).toInstant().isAfter(now.minus(LEFTOVER_AGE))) {
                return;
            }
            Files.createDirectories(root);
            Files.writeString(marker, now.toString());
        } catch (IOException e) {
            log.warn("Unable to prune the shared J2CL cache " + root + ": " + e.getMessage());
            return;
        }
        Instant expired = now.minus(Duration.ofDays(maxAgeDays));
        Instant leftover = now.minus(LEFTOVER_AGE);
        for (Path version : list(root)) {
            if (!Files.isDirectory(version)) continue;
            for (Path dependency : list(version)) {
                for (Path entry : list(dependency)) {
                    String name = entry.getFileName().toString();
                    Instant used = modified(entry);
                    if (name.startsWith(TEMPORARY) || name.startsWith(QUARANTINED) || name.startsWith(EXPIRED)) {
                        if (used.isBefore(leftover)) deleteDirectoryRecursive(entry);
                    } else if (used.isBefore(expired)) {
                        Path aside = dependency.resolve(EXPIRED + name + "-" + UUID.randomUUID());
                        if (move(entry, aside)) deleteDirectoryRecursive(aside);
                    }
                }
                deleteIfEmpty(dependency);
            }
            deleteIfEmpty(version);
        }
    }

    private static List<Path> list(Path directory) {
        if (!Files.isDirectory(directory)) return List.of();
        try (Stream<Path> children = Files.list(directory)) {
            return children.toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static Instant modified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toInstant();
        } catch (IOException e) {
            return Instant.now(); // gone or unreadable: leave it to the next prune
        }
    }

    private static void deleteIfEmpty(Path directory) {
        try {
            Files.deleteIfExists(directory);
        } catch (IOException e) {
            // not empty, or another build just added to it
        }
    }

    /** Moves a folder atomically; false if the target already exists or the source is gone. */
    private static boolean move(Path from, Path to) {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (FileAlreadyExistsException | DirectoryNotEmptyException | java.nio.file.NoSuchFileException e) {
            return false;
        } catch (AtomicMoveNotSupportedException e) {
            throw new IllegalStateException("The shared J2CL cache needs a file system that moves folders atomically", e);
        } catch (IOException e) {
            // Renaming onto a folder that isn't empty fails with a plain FileSystemException on some systems (macOS:
            // "Directory not empty"): another build published it first
            if (Files.isDirectory(to) || !Files.exists(from)) {
                return false;
            }
            throw new UncheckedIOException(e);
        }
    }

    /** One stage's entry. */
    public final class Entry {
        private final Path directory;
        private final OutputTypes stage;
        private final SortedMap<String, Object> key;

        private Entry(Path directory, OutputTypes stage, SortedMap<String, Object> key) {
            this.directory = directory;
            this.stage = stage;
            this.key = key;
        }

        public Path directory() {
            return directory;
        }

        /** Where the stage's output is, once published. */
        public Path output() {
            return directory.resolve(OUTPUT);
        }

        /**
         * Whether the entry exists and matches its manifest. One that doesn't match is moved aside, with a warning
         * naming what differed, and the caller rebuilds it. Using an entry marks it as recently used.
         */
        public boolean isUsable() {
            if (!Files.isDirectory(directory)) {
                return false;
            }
            String problem = check();
            if (problem == null) {
                try {
                    Files.setLastModifiedTime(directory, FileTime.from(Instant.now()));
                } catch (IOException e) {
                    // only affects pruning
                }
                return true;
            }
            Path aside = directory.resolveSibling(QUARANTINED + directory.getFileName() + "-" + UUID.randomUUID());
            if (move(directory, aside)) {
                log.warn("Shared J2CL cache entry " + directory + " is damaged (" + problem + "); moved it to "
                        + aside + " and rebuilding it");
            }
            return false;
        }

        /** What's wrong with the entry, or null if it matches its manifest. */
        private String check() {
            Manifest manifest;
            try {
                manifest = GSON.fromJson(Files.readString(directory.resolve(MANIFEST)), Manifest.class);
            } catch (IOException | JsonParseException e) {
                return "unreadable " + MANIFEST + ": " + e.getMessage();
            }
            if (manifest == null || manifest.files == null) {
                return "incomplete " + MANIFEST;
            }
            Map<String, FileInfo> actual;
            try {
                actual = describe(output(), verify);
            } catch (UncheckedIOException e) {
                return "unreadable output: " + e.getCause().getMessage();
            }
            for (Map.Entry<String, FileInfo> expected : manifest.files.entrySet()) {
                FileInfo found = actual.get(expected.getKey());
                if (found == null) {
                    return expected.getKey() + " is missing";
                }
                if (found.size != expected.getValue().size) {
                    return expected.getKey() + " has " + found.size + " bytes instead of " + expected.getValue().size;
                }
                if (verify && !found.sha256.equals(expected.getValue().sha256)) {
                    return expected.getKey() + " has changed";
                }
            }
            for (String name : actual.keySet()) {
                if (!manifest.files.containsKey(name)) {
                    return name + " was added";
                }
            }
            return null;
        }

        /** A new temporary folder to build the entry in; the stage writes its output to {@code <it>/out}. */
        public Path begin() {
            Path work = directory.resolveSibling(TEMPORARY + directory.getFileName() + "-" + UUID.randomUUID());
            try {
                Files.createDirectories(work.resolve(OUTPUT));
            } catch (IOException e) {
                throw new UncheckedIOException("Unable to create " + work, e);
            }
            return work;
        }

        /**
         * Publishes a finished build of the entry: writes its manifest, then moves the folder into place. If another
         * build published the entry first, this copy is discarded and theirs is used.
         */
        public void publish(Path work, String builtBy) {
            Manifest manifest = new Manifest();
            manifest.key = key;
            manifest.plugin = Versions.PLUGIN_VERSION;
            manifest.stage = stage.getName();
            manifest.built = Instant.now().toString();
            manifest.builtBy = builtBy;
            manifest.files = describe(work.resolve(OUTPUT), true);
            try {
                Files.writeString(work.resolve(MANIFEST), GSON.toJson(manifest));
            } catch (IOException e) {
                throw new UncheckedIOException("Unable to write the manifest of " + directory, e);
            }
            if (!move(work, directory)) {
                discard(work);
            }
        }

        /** Deletes a temporary folder from {@link #begin()}. */
        public void discard(Path work) {
            deleteDirectoryRecursive(work);
        }
    }

    /** Each regular file under a folder, by its path relative to it, with its size and (when asked) its SHA-256. */
    private static Map<String, FileInfo> describe(Path folder, boolean withHashes) {
        Map<String, FileInfo> files = new TreeMap<>();
        if (!Files.isDirectory(folder)) {
            return files;
        }
        try (Stream<Path> walk = Files.walk(folder)) {
            for (Path file : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                FileInfo info = new FileInfo();
                info.size = Files.size(file);
                info.sha256 = withHashes ? sha256(file) : null;
                files.put(folder.relativize(file).toString().replace('\\', '/'), info);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return files;
    }

    private static String sha256(Path file) throws IOException {
        Hasher hasher = Hashing.sha256().newHasher();
        byte[] buffer = new byte[65536];
        try (InputStream in = Files.newInputStream(file)) {
            for (int read; (read = in.read(buffer)) > 0; ) {
                hasher.putBytes(buffer, 0, read);
            }
        }
        return hasher.hash().toString();
    }

    @SuppressWarnings("unused") // read and written by Gson
    private static final class Manifest {
        SortedMap<String, Object> key;
        String plugin;
        String stage;
        String built;
        String builtBy;
        Map<String, FileInfo> files;
    }

    @SuppressWarnings("unused") // read and written by Gson
    private static final class FileInfo {
        long size;
        String sha256;
    }
}
