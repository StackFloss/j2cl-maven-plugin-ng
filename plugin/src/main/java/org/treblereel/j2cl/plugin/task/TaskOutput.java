package org.treblereel.j2cl.plugin.task;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Stream;

public class TaskOutput {

    private final List<Path> output;

    public TaskOutput(List<Path> output) {
        this.output = output;
    }

    public List<Path> paths() {
        return output;
    }

    public TaskOutput filter(PathMatcher... filters) {
        return new FilteredOutput(this, filters);
    }

    /**
     * The files of each output, in the outputs' order, each output's sorted by relative path. The order must not depend
     * on the file system's listing order or on where the build directory is: Closure keeps the order of inputs it
     * doesn't need to reorder, so it decides the optimized output byte for byte.
     */
    public List<FileEntry> files() {
        List<FileEntry> result = new ArrayList<>();
        for (Path outputPath : output) {
            if (!Files.exists(outputPath)) continue;
            try (Stream<Path> stream = Files.walk(outputPath)) {
                stream.filter(Files::isRegularFile)
                        .map(p -> new FileEntry(outputPath.relativize(p), p, outputPath))
                        .sorted(Comparator.comparing(e -> e.getSourcePath().toString().replace('\\', '/')))
                        .forEach(result::add);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
        return result;
    }

    protected class FilteredOutput extends TaskOutput {

        private final PathMatcher[] filters;
        private final TaskOutput wrapped;

        public FilteredOutput(TaskOutput output, PathMatcher... filters) {
            super(output.output);
            this.wrapped = output;
            this.filters = filters;
        }

        public TaskOutput filter(PathMatcher... filters) {
            HashSet<PathMatcher> allMatchers = new HashSet<>(Arrays.asList(this.filters));
            allMatchers.addAll(Arrays.asList(filters));
            return new FilteredOutput(wrapped, allMatchers.toArray(filters));
        }

        public List<FileEntry> files() {
            List<FileEntry> files = super.files();
            return files.stream()
                    .filter(entry -> Files.isRegularFile(entry.getAbsolutePath()))
                    .filter(entry -> Arrays.stream(filters).anyMatch(f -> f.matches(entry.getSourcePath())))
                    .toList();
        }
    }
}
