package org.treblereel.j2cl.plugin.task;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipFile;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.TypeElement;
import javax.tools.StandardLocation;

import org.apache.maven.model.Build;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.treblereel.j2cl.plugin.context.BuildContext;
import org.treblereel.j2cl.plugin.log.BuildLog;
import org.treblereel.j2cl.plugin.model.Dependency;
import org.treblereel.j2cl.plugin.model.ReactorDependency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A reactor processor that is compiled but not packaged reaches Turbine as a target/classes directory. */
class TurbineClasspathDirectoryTest {
    @TempDir
    Path directory;

    @AfterEach
    void clearTasks() {
        TaskInput.clearCache();
    }

    @Test
    void compilesAgainstAndRunsProcessorsFromClassDirectories() throws Exception {
        Path classes = directory.resolve("processor/target/classes");
        for (Class<?> type : List.of(TurbineClasspathDirectoryTest.class, Marker.class, MarkerProcessor.class)) {
            String name = type.getName().replace('.', '/') + ".class";
            Path target = Files.createDirectories(classes.resolve(name).getParent()).resolve(classes.resolve(name).getFileName());
            try (var input = type.getClassLoader().getResourceAsStream(name)) {
                Files.write(target, java.util.Objects.requireNonNull(input).readAllBytes());
            }
        }
        Path source = Files.createDirectories(directory.resolve("app/src")).resolve("App.java");
        Files.writeString(source, "@" + Marker.class.getCanonicalName() + " public class App {}");

        MavenProject project = new MavenProject();
        project.setGroupId("test");
        project.setArtifactId("app");
        project.setVersion("1");
        Build build = new Build();
        build.setDirectory(directory.resolve("app/target").toString());
        project.setBuild(build);
        ReactorDependency dependency = new ReactorDependency(project, null) {
            public Collection<Dependency> getDependencies() { return List.of(); }
        };

        try (BuildContext context = new BuildContext(project, null, null, null)) {
            TurbineCodeTask task = new TurbineCodeTask(dependency, context, LOG);
            Path output = Files.createDirectories(task.outputPath());
            task.doCompile(List.of(source.toString()), Set.of(classes.toString()), List.of(classes.toString()),
                    List.of(MarkerProcessor.class.getName()), List.of(), output.resolve("output.jar").toFile());

            assertEquals("App", Files.readString(output.resolve("marked.txt")));
            assertTrue(Files.exists(output.resolve("output.jar")));
        }
    }

    @Test
    void packagesDirectoriesAndKeepsFiles() throws Exception {
        Path classes = Files.createDirectories(directory.resolve("classes/com/example"));
        Files.writeString(classes.resolve("A.class"), "a");
        Files.writeString(directory.resolve("classes/root.txt"), "r");
        Path jar = Files.writeString(directory.resolve("lib.jar"), "not a directory");

        List<String> result = TurbineCodeTask.jarDirectories(
                List.of(directory.resolve("classes").toString(), jar.toString()), directory.resolve("out"));

        assertEquals(jar.toString(), result.get(1));
        try (ZipFile zip = new ZipFile(result.get(0))) {
            Set<String> names = new TreeSet<>();
            zip.stream().forEach(entry -> names.add(entry.getName()));
            assertEquals(Set.of("com/example/A.class", "root.txt"), names);
        }
    }

    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.TYPE)
    public @interface Marker {
    }

    public static class MarkerProcessor extends AbstractProcessor {
        @Override
        public Set<String> getSupportedAnnotationTypes() { return Set.of(Marker.class.getCanonicalName()); }
        @Override
        public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }
        @Override
        public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
            if (annotations.isEmpty()) return false;
            StringBuilder marked = new StringBuilder();
            for (TypeElement annotation : annotations) {
                for (Element element : round.getElementsAnnotatedWith(annotation)) {
                    marked.append(element.getSimpleName());
                }
            }
            try (var writer = processingEnv.getFiler()
                    .createResource(StandardLocation.SOURCE_OUTPUT, "", "marked.txt").openWriter()) {
                writer.write(marked.toString());
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return false;
        }
    }

    private static final BuildLog LOG = (BuildLog) Proxy.newProxyInstance(BuildLog.class.getClassLoader(),
            new Class<?>[]{BuildLog.class}, (proxy, method, args) -> null);
}
