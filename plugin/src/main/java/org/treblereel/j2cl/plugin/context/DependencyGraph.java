package org.treblereel.j2cl.plugin.context;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Function;

import org.treblereel.j2cl.plugin.model.Dependency;
import org.treblereel.j2cl.plugin.model.JarDependency;

/**
 * The modules of one build, each with the modules it depends on and the modules that depend on it. Collecting it asks
 * Maven for every module's dependencies once; everything else that needs the graph during that build reads it from here.
 */
public final class DependencyGraph {
    private final Map<String, Dependency> modules = new LinkedHashMap<>();
    private final Map<String, Set<String>> children = new HashMap<>();
    private final Map<String, Set<String>> consumers = new HashMap<>();
    private final Map<String, SortedMap<String, String>> jarFingerprints = new HashMap<>();

    private DependencyGraph() {
    }

    public static DependencyGraph collect(Dependency root) {
        DependencyGraph graph = new DependencyGraph();
        graph.add(root);
        return graph;
    }

    /** Adds a module and everything it depends on, unless the graph already holds it. */
    synchronized void add(Dependency module) {
        if (modules.putIfAbsent(module.key(), module) != null) {
            return;
        }
        Set<String> moduleChildren = new LinkedHashSet<>();
        children.put(module.key(), moduleChildren);
        for (Dependency dependency : module.getDependencies()) {
            moduleChildren.add(dependency.key());
            consumers.computeIfAbsent(dependency.key(), key -> new LinkedHashSet<>()).add(module.key());
            add(dependency);
        }
    }

    synchronized Collection<Dependency> modules() {
        return List.copyOf(modules.values());
    }

    synchronized Set<String> consumers(String key) {
        return consumers.getOrDefault(key, Set.of());
    }

    /**
     * The jars a module compiles against, directly or transitively, by key, with the hash of each one's contents.
     * Computed once per module: the graph lives for one build, and its jars don't change during it.
     */
    synchronized SortedMap<String, String> jarFingerprint(Dependency module, Function<Dependency, String> hash) {
        add(module);
        SortedMap<String, String> fingerprint = jarFingerprints.get(module.key());
        if (fingerprint != null) {
            return fingerprint;
        }
        fingerprint = new TreeMap<>();
        Set<String> visited = new HashSet<>();
        Queue<String> queue = new ArrayDeque<>(children.get(module.key()));
        while (!queue.isEmpty()) {
            String key = queue.poll();
            if (visited.add(key)) {
                Dependency dependency = modules.get(key);
                if (dependency instanceof JarDependency) {
                    fingerprint.put(key, hash.apply(dependency));
                }
                queue.addAll(children.get(key));
            }
        }
        fingerprint = Collections.unmodifiableSortedMap(fingerprint);
        jarFingerprints.put(module.key(), fingerprint);
        return fingerprint;
    }
}
