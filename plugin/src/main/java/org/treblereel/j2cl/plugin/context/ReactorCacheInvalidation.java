package org.treblereel.j2cl.plugin.context;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Predicate;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import org.treblereel.j2cl.plugin.model.BuildStatus;
import org.treblereel.j2cl.plugin.model.Dependency;
import org.treblereel.j2cl.plugin.task.TaskInput;

/** Invalidates changed inputs and their consumers before a cached root task can return. */
public final class ReactorCacheInvalidation {
    private ReactorCacheInvalidation() {
    }

    public static Set<String> invalidate(Dependency root, Path outputDirectory) {
        return invalidate(DependencyGraph.collect(root), outputDirectory, dependency -> false);
    }

    /**
     * Invalidates the build's changed modules and their consumers, and gives the build context the dependency graph
     * collected to do so, for the stages that run next. Dependencies in the shared cache are keyed by their contents,
     * so never stale.
     */
    public static Set<String> invalidate(Dependency root, BuildContext context) {
        DependencyGraph graph = DependencyGraph.collect(root);
        context.setDependencyGraph(graph);
        return invalidate(graph, context.getOutputDirectory(), context::isShared);
    }

    private static Set<String> invalidate(DependencyGraph graph, Path outputDirectory, Predicate<Dependency> shared) {
        Set<String> dirty = new LinkedHashSet<>();
        for (Dependency module : graph.modules()) {
            if (!shared.test(module) && hasChanged(module, outputDirectory)) {
                markConsumers(module.key(), graph, dirty);
            }
        }
        for (String key : dirty) {
            TaskInput.clearCacheForDependency(key);
            try {
                Files.deleteIfExists(outputDirectory.resolve(key).resolve(".success"));
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to invalidate reactor module " + key, e);
            }
        }
        return Set.copyOf(dirty);
    }

    private static boolean hasChanged(Dependency module, Path outputDirectory) {
        Path marker = outputDirectory.resolve(module.key()).resolve(".success");
        if (!Files.isRegularFile(marker)) {
            return true;
        }
        try {
            BuildStatus status = new Gson().fromJson(Files.readString(marker), BuildStatus.class);
            return status == null || status.getHash() == null || status.getOutputTypes() == null
                    || !status.getHash().equals(module.getHash());
        } catch (JsonParseException e) {
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read reactor cache marker " + marker, e);
        }
    }

    private static void markConsumers(String key, DependencyGraph graph, Set<String> dirty) {
        if (dirty.add(key)) {
            for (String consumer : graph.consumers(key)) {
                markConsumers(consumer, graph, dirty);
            }
        }
    }
}
