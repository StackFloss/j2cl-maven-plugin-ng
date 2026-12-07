package org.treblereel.j2cl.plugin.task;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

import com.google.gson.Gson;
import org.treblereel.j2cl.plugin.context.BuildContext;
import org.treblereel.j2cl.plugin.context.SharedCache;
import org.treblereel.j2cl.plugin.log.BuildLog;
import org.treblereel.j2cl.plugin.model.BuildStatus;
import org.treblereel.j2cl.plugin.model.Dependency;
import org.treblereel.j2cl.plugin.model.JarDependency;

import static org.treblereel.j2cl.plugin.utils.FileUtils.deleteDirectoryRecursive;

public abstract class TaskInput {

    private static final Map<String, CompletableFuture<Path>> tasks = new ConcurrentHashMap<>();
    private static final Gson gson = new Gson();

    public static void clearCache() {
        tasks.clear();
    }

    public static void clearCacheForDependency(String dependencyKey) {
        tasks.keySet().removeIf(k -> k.startsWith(dependencyKey + "_"));
    }

    protected final Dependency dependency;
    protected final BuildContext buildContext;
    protected final BuildLog logger;

    public TaskInput(Dependency dep, BuildContext buildContext, BuildLog logger) {
        this.dependency = dep;
        this.buildContext = buildContext;
        this.logger = logger;
    }

    public abstract OutputTypes getOutputTypes();

    public CompletableFuture<Path> runTask() {
        return tasks.computeIfAbsent(key(), k -> resolve());
    }

    private CompletableFuture<Path> resolve() {
        if(buildContext.hasFailed()) {
            CompletableFuture<Path> failedFuture = new CompletableFuture<>();
            failedFuture.completeExceptionally(new RuntimeException("Build has already failed, skipping task " + key()));
            return failedFuture;
        }
        return CompletableFuture
                .runAsync(doProcess(), buildContext.executor())
                .thenApplyAsync(v -> outputPath(), buildContext.executor())
                .exceptionally(ex -> {
                    buildContext.markFailed();
                    markFailed();
                    logger.error("Failed to process task " + key() + ": " + ex.getMessage());
                    throw new CompletionException("Task " + key() + " failed", ex);
                });
    }

    private boolean beforeProcess() {
        if (!outputPath().toFile().exists()) {
            insureOutputDirectoryExists();
            outputPath().toFile().mkdirs();
            markFailed();
        } else {
            if (hasSuccessMarker()) {
                return false;
            } else {
                deleteDirectoryRecursive(outputPath());
                insureOutputDirectoryExists();
                outputPath().toFile().mkdirs();
                markFailed();
            }
        }
        logger.info(String.format("Starting  task %s for %s", getOutputTypes().getName(), dependency.key()));
        return true;
    }

    private void afterProcess(double startTime) {
        markSuccess();
        logger.info(String.format("Completed task %s for %s in %.2f seconds", getOutputTypes().getName(), dependency.key(), (System.currentTimeMillis() - startTime) / 1000.0));
    }

    private Runnable doProcess() {
        return () -> {
            double startTime = System.currentTimeMillis();
            if (isShared()) {
                processShared(startTime);
                return;
            }
            boolean doContinue = beforeProcess();
            if (doContinue) {
                process();
                afterProcess(startTime);
            }
        };
    }


    public abstract void process();

    private SharedCache.Entry sharedEntry;
    // The temporary folder process() writes to while a shared stage is built; null otherwise
    private volatile Path sharedWork;

    /**
     * Whether this stage's output lives in the shared cache ({@link BuildContext#isShared}). The stages that publish
     * the application into the webapp directory never do.
     */
    protected boolean isShared() {
        return getOutputTypes() != OutputTypes.FINAL_TASK && getOutputTypes() != OutputTypes.BUNDLED_JS_APP
                && buildContext.isShared(dependency);
    }

    private SharedCache.Entry sharedEntry() {
        if (sharedEntry == null) {
            SortedMap<String, Object> key = new TreeMap<>();
            key.put("stage", getOutputTypes().getName());
            key.put("dependency", dependency.key());
            key.put("hash", buildContext.dependencyHash(dependency));
            key.put("configuration", buildContext.configurationHash(getOutputTypes()));
            key.put("dependencies", dependencyHashes());
            sharedEntry = buildContext.getSharedCache().entry(dependency.key(), getOutputTypes(), key);
        }
        return sharedEntry;
    }

    /** Uses the shared entry if it exists and is intact; otherwise builds it in a temporary folder and publishes it. */
    private void processShared(double startTime) {
        SharedCache.Entry entry = sharedEntry();
        if (entry.isUsable()) {
            logger.info(String.format("Reusing   task %s for %s from %s", getOutputTypes().getName(), dependency.key(), entry.directory()));
            return;
        }
        logger.info(String.format("Starting  task %s for %s", getOutputTypes().getName(), dependency.key()));
        Path work = entry.begin();
        sharedWork = work.resolve(SharedCache.OUTPUT);
        try {
            process();
            sharedWork = null;
            entry.publish(work, String.valueOf(buildContext.getProjectBaseDir()));
        } catch (RuntimeException | Error e) {
            sharedWork = null;
            entry.discard(work);
            throw e;
        }
        logger.info(String.format("Completed task %s for %s in %.2f seconds", getOutputTypes().getName(), dependency.key(), (System.currentTimeMillis() - startTime) / 1000.0));
    }

    /** Where this stage's output is once the stage has finished: unlike {@link #outputPath()}, never a temporary folder. */
    protected Path publishedOutputPath() {
        return isShared() ? sharedEntry().output() : outputPath();
    }

    protected String key() {
        return String.format("%s_%s", dependency.key(), getOutputTypes().getName());
    }

    protected void insureOutputDirectoryExists() {
        buildContext.getOutputDirectory().toFile().mkdirs();
        if (!buildContext.getOutputDirectory().toFile().exists()) {
            throw new RuntimeException(String.format("Unable to create output directory %s", buildContext.getOutputDirectory()));
        }
        Path taskOutputPath = buildContext.getOutputDirectory().resolve(dependency.key());
        taskOutputPath.toFile().mkdirs();
        if (!taskOutputPath.toFile().exists()) {
            throw new RuntimeException(String.format("Unable to create task output directory %s", taskOutputPath));
        }
    }

    protected TaskOutput input(Dependency dependencies, OutputTypes outputTypes) {
        return input(List.of(dependencies), outputTypes);
    }

    protected TaskOutput input(Collection<Dependency> dependencies, OutputTypes outputTypes) {
        List<CompletableFuture<Path>> tasks = dependencies.stream()
                .map(d -> TaskInputFactory.create(d, buildContext, outputTypes, logger).runTask())
                .toList();
        try {
            CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new)).join();
            return new TaskOutput(tasks.stream()
                    .map(CompletableFuture::join)
                    .toList());
        } catch (CompletionException e) {
            throw new RuntimeException("Input tasks failed", e.getCause());
        }
    }

    protected static PathMatcher withSuffix(String suffix) {
        return new PathMatcher() {
            @Override
            public boolean matches(Path p) {
                return p.getFileName().toString().endsWith(suffix);
            }

            @Override
            public String toString() {
                return "Filenames that end with " + suffix;
            }
        };
    }

    protected static PathMatcher filename(String filename) {
        return new PathMatcher() {
            @Override
            public boolean matches(Path p) {
                return p.getFileName().equals(Path.of(filename));
            }

            @Override
            public String toString() {
                return "Filenames that equal " + filename;
            }
        };
    }

    protected Path outputPath() {
        if (isShared()) {
            Path work = sharedWork;
            return work != null ? work : sharedEntry().output();
        }
        return getOutputDirectory().resolve(getOutputTypes().getName());
    }

    protected Path getOutputDirectory() {
        return buildContext.getOutputDirectory().resolve(dependency.key());
    }

    private void markFailed() {
        if (isShared()) {
            return; // a failed shared stage never published anything
        }
        Path dir = getOutputDirectory();
        try {
            Files.createDirectories(dir);
            Path failedMarker = dir.resolve(".failed");
            if (!Files.exists(failedMarker)) {
                Files.createFile(failedMarker);
            }
            BuildStatus status = readStatus();
            if (status != null) {
                // Preserve successful upstream stages when only this stage's configuration changes.
                status.getOutputTypes().remove(getOutputTypes());
                status.getConfigurationHashes().remove(getOutputTypes());
                // These alternative pipelines publish into the same webapp directory.
                if (getOutputTypes() == OutputTypes.FINAL_TASK || getOutputTypes() == OutputTypes.BUNDLED_JS_APP) {
                    status.getOutputTypes().remove(OutputTypes.FINAL_TASK);
                    status.getOutputTypes().remove(OutputTypes.BUNDLED_JS_APP);
                    status.getConfigurationHashes().remove(OutputTypes.FINAL_TASK);
                    status.getConfigurationHashes().remove(OutputTypes.BUNDLED_JS_APP);
                }
                writeStatus(status);
            } else {
                Files.deleteIfExists(dir.resolve(".success"));
            }
        } catch (IOException e) {
            throw new RuntimeException("Unable to invalidate task " + key(), e);
        }
    }

    protected void markSuccess() {
        try {
            BuildStatus status = readStatus();
            String sourceHash = dependency.getHash();
            if (status == null || !java.util.Objects.equals(sourceHash, status.getHash())) {
                status = new BuildStatus();
                status.setHash(sourceHash);
                status.setOutputTypes(new HashSet<>());
                status.setConfigurationHashes(new java.util.EnumMap<>(OutputTypes.class));
            }
            status.getOutputTypes().add(getOutputTypes());
            status.getConfigurationHashes().put(getOutputTypes(), stageHash());
            writeStatus(status);
            Files.deleteIfExists(getOutputDirectory().resolve(".failed"));
        } catch (IOException e) {
            throw new RuntimeException("Unable to write success marker for " + key(), e);
        }
    }

    private BuildStatus readStatus() throws IOException {
        Path marker = getOutputDirectory().resolve(".success");
        if (!Files.isRegularFile(marker)) {
            return null;
        }
        try {
            BuildStatus status = gson.fromJson(Files.readString(marker, StandardCharsets.UTF_8), BuildStatus.class);
            // Legacy markers (including empty JAR markers) are rebuilt once.
            return status == null || status.getOutputTypes() == null || status.getConfigurationHashes() == null
                    ? null : status;
        } catch (com.google.gson.JsonParseException e) {
            return null;
        }
    }

    private void writeStatus(BuildStatus status) throws IOException {
        Path marker = getOutputDirectory().resolve(".success");
        Path temporary = Files.createTempFile(getOutputDirectory(), ".success-", ".tmp");
        try {
            Files.writeString(temporary, gson.toJson(status), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, marker, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temporary, marker, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    protected boolean hasSuccessMarker() {
        // Published files live outside the task cache and may have been removed independently.
        if (getOutputTypes() == OutputTypes.FINAL_TASK || getOutputTypes() == OutputTypes.BUNDLED_JS_APP) {
            return false;
        }
        try {
            BuildStatus status = readStatus();
            if (status == null || !status.getOutputTypes().contains(getOutputTypes())
                    || !stageHash().equals(status.getConfigurationHashes().get(getOutputTypes()))) {
                return false;
            }
            return java.util.Objects.equals(status.getHash(), dependency.getHash());
        } catch (IOException e) {
            throw new RuntimeException("Unable to read success marker for " + key(), e);
        }
    }

    /**
     * The hash a stage's success marker records: the build configuration for the stage and, for every stage after
     * {@link OutputTypes#STRIPPED_SOURCES}, the contents of the jars this dependency compiles against. A jar's bytecode
     * and JavaScript depend on its dependencies' classes, so a change to any of them (another version, a rebuilt
     * snapshot) rebuilds those stages even when the jar itself is unchanged. Reactor modules aren't included: a change to
     * one invalidates its consumers through {@code ReactorCacheInvalidation}.
     */
    protected String stageHash() {
        String configuration = buildContext.configurationHash(getOutputTypes());
        SortedMap<String, String> dependencies = dependencyHashes();
        if (dependencies.isEmpty()) {
            return configuration;
        }
        return com.google.common.hash.Hashing.sha256()
                .hashString(gson.toJson(List.of(configuration, dependencies)), StandardCharsets.UTF_8).toString();
    }

    /** The jars this stage compiles against, by key, with the hash of each one's contents. Empty for source preparation. */
    protected SortedMap<String, String> dependencyHashes() {
        SortedMap<String, String> hashes = new TreeMap<>();
        if (getOutputTypes() == OutputTypes.UNZIPPED_DEPENDENCIES || getOutputTypes() == OutputTypes.STRIPPED_SOURCES) {
            return hashes;
        }
        for (Dependency current : getFlattenDependencies()) {
            if (current instanceof JarDependency) {
                hashes.put(current.key(), buildContext.dependencyHash(current));
            }
        }
        return hashes;
    }

    protected List<Dependency> getFlattenDependencies() {
        Set<Dependency> processed = new HashSet<>();
        List<Dependency> result = new ArrayList<>();
        Queue<Dependency> queue = new LinkedList<>(dependency.getDependencies());
        while (!queue.isEmpty()) {
            Dependency current = queue.poll();
            if (!processed.contains(current)) {
                result.add(current);
                processed.add(current);
                queue.addAll(current.getDependencies());
            }
        }
        return result;
    }

}
