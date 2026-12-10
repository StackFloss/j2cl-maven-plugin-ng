package org.treblereel.j2cl.plugin.task;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.google.turbine.diag.TurbineError;
import com.google.turbine.main.Main;
import org.treblereel.j2cl.plugin.context.BuildContext;
import org.treblereel.j2cl.plugin.log.BuildLog;
import org.treblereel.j2cl.plugin.model.Dependency;
import org.treblereel.j2cl.plugin.tools.TurbineRunner;

public class TurbineCodeTask extends ByteCodeTask {

    public TurbineCodeTask(Dependency dep, BuildContext buildContext, BuildLog logger) {
        super(dep, buildContext, logger);
    }

    @Override
    protected void doCompile(List<String> sources, Set<String> moduleDependencies,
                             List<String> annotationProcessorJars,
                             List<String> annotationProcessorNames,
                             List<String> javacOpts, File output) {
        if (buildContext.isWatchMode() && !annotationProcessorNames.isEmpty() && !sources.isEmpty()) {
            super.doCompile(sources, moduleDependencies, annotationProcessorJars,
                    annotationProcessorNames, javacOpts, output);
        } else {
            compileWithTurbine(sources, moduleDependencies, annotationProcessorJars,
                    annotationProcessorNames, javacOpts, output);
        }
    }

    private void compileWithTurbine(List<String> sources, Set<String> moduleDependencies,
                                    List<String> annotationProcessorJars,
                                    List<String> annotationProcessorNames,
                                    List<String> javacOpts, File output) {
        List<String> processorPath = new ArrayList<>(annotationProcessorJars);
        processorPath.addAll(moduleDependencies);
        // Turbine reads every classpath entry as a jar, but a reactor module that was compiled and not packaged in
        // this session (e.g. `mvn compile`) resolves to its target/classes directory. The processor path is a
        // class loader and accepts directories as they are.
        List<String> classpath = jarDirectories(moduleDependencies,
                getOutputDirectory().resolve(getOutputTypes().getName() + "-classpath"));

        List<String> arguments = new ArrayList<>(List.of("--output", output.toString(),
                "--gensrc_output", outputPath().toString(), "--resource_output", outputPath().toString(), "--sources"));
        arguments.addAll(sources);
        arguments.add("--processorpath");
        arguments.addAll(processorPath);
        arguments.add("--processors");
        arguments.addAll(annotationProcessorNames);
        arguments.add("--classpath");
        arguments.addAll(classpath);
        arguments.add("--javacopts");
        arguments.addAll(javacOpts);
        arguments.addAll(List.of("-source", "21", "-target", "21", "--release", "21", "--"));
        try {
            if (File.separatorChar == '\\') {
                TurbineRunner.compile(arguments);
            } else {
                Main.Result result = Main.compile(arguments.toArray(String[]::new));
                result.processorStatistics().processingTime().forEach((k, d) -> {
                    logger.debug("Turbine " + k + " took " + d.toMillis() + "ms");
                });
            }
        } catch (TurbineError e) {
            // The build log shows only this message, so it carries Turbine's diagnostics.
            throw new RuntimeException(
                    "Turbine compilation failed at dependency " + dependency.key() + ": " + e.getMessage(), e);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Returns {@code entries} with every directory replaced by a jar of its contents, written to
     * {@code jarDirectory}; other entries are returned unchanged.
     */
    static List<String> jarDirectories(Collection<String> entries, Path jarDirectory) {
        List<String> result = new ArrayList<>(entries.size());
        int index = 0;
        for (String entry : entries) {
            Path path = Path.of(entry);
            if (!Files.isDirectory(path)) {
                result.add(entry);
                continue;
            }
            Path jar = jarDirectory.resolve(index++ + "-" + path.getFileName() + ".jar");
            writeJar(path, jar);
            result.add(jar.toString());
        }
        return result;
    }

    private static void writeJar(Path directory, Path jar) {
        try {
            Files.createDirectories(jar.getParent());
            try (OutputStream out = Files.newOutputStream(jar);
                 ZipOutputStream zip = new ZipOutputStream(out);
                 Stream<Path> files = Files.walk(directory)) {
                for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                    zip.putNextEntry(new ZipEntry(directory.relativize(file).toString().replace(File.separatorChar, '/')));
                    Files.copy(file, zip);
                    zip.closeEntry();
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to package classpath directory " + directory, e);
        }
    }
}
