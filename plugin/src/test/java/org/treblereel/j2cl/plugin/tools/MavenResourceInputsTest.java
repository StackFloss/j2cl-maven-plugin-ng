package org.treblereel.j2cl.plugin.tools;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.DefaultMavenExecutionResult;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.Resource;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class MavenResourceInputsTest {
    @TempDir
    Path directory;

    @Test
    void ignoresSessionPropertiesWhenNoResourceIsFiltered() throws Exception {
        MavenProject project = project(false, "greeting=${greeting.text}");
        String before = MavenResourceInputs.fingerprint(project, false, session("hello", "Non-zero based", "ttys001"));
        String after = MavenResourceInputs.fingerprint(project, false,
                session("goodbye", "Non-zero disjoint base", "ttys002"));
        assertEquals(before, after);
    }

    @Test
    void tracksOnlyTheSessionPropertiesAFilteredResourceUses() throws Exception {
        MavenProject project = project(true, "greeting=${greeting.text}");
        String fingerprint = MavenResourceInputs.fingerprint(project, false, session("hello", "Non-zero based", "ttys001"));
        // A new terminal or another JVM heap layout doesn't change what filtering produces.
        assertEquals(fingerprint, MavenResourceInputs.fingerprint(project, false,
                session("hello", "Non-zero disjoint base", "ttys002")));
        // A property the resource refers to does.
        assertNotEquals(fingerprint, MavenResourceInputs.fingerprint(project, false,
                session("goodbye", "Non-zero based", "ttys001")));
    }

    @Test
    void followsReferencesThroughProjectProperties() throws Exception {
        MavenProject project = project(true, "greeting=${greeting}");
        project.getProperties().setProperty("greeting", "${greeting.text}");
        assertNotEquals(MavenResourceInputs.fingerprint(project, false, session("hello", "Non-zero based", "ttys001")),
                MavenResourceInputs.fingerprint(project, false, session("goodbye", "Non-zero based", "ttys001")));
    }

    @Test
    void tracksSessionPropertiesTheResourcesPluginConfigurationUses() throws Exception {
        MavenProject project = project(true, "greeting=hello");
        Plugin plugin = new Plugin();
        plugin.setGroupId("org.apache.maven.plugins");
        plugin.setArtifactId("maven-resources-plugin");
        Xpp3Dom configuration = new Xpp3Dom("configuration");
        Xpp3Dom encoding = new Xpp3Dom("encoding");
        encoding.setValue("${res.enc}");
        configuration.addChild(encoding);
        plugin.setConfiguration(configuration);
        project.getBuild().addPlugin(plugin);
        MavenSession utf8 = session("hello", "Non-zero based", "ttys001");
        utf8.getUserProperties().setProperty("res.enc", "UTF-8");
        MavenSession latin1 = session("hello", "Non-zero based", "ttys001");
        latin1.getUserProperties().setProperty("res.enc", "ISO-8859-1");
        assertNotEquals(MavenResourceInputs.fingerprint(project, false, utf8),
                MavenResourceInputs.fingerprint(project, false, latin1));
    }

    @Test
    void readsARelativeResourceDirectoryFromTheProjectBasedir() throws Exception {
        MavenProject project = project(true, "greeting=${greeting.text}");
        project.getBuild().getResources().get(0).setDirectory("src/main/resources");
        assertNotEquals(MavenResourceInputs.fingerprint(project, false, session("hello", "Non-zero based", "ttys001")),
                MavenResourceInputs.fingerprint(project, false, session("goodbye", "Non-zero based", "ttys001")));
    }

    private MavenProject project(boolean filtering, String contents) throws Exception {
        Path resources = Files.createDirectories(directory.resolve("src/main/resources"));
        Files.writeString(resources.resolve("app.properties"), contents);
        Model model = new Model();
        model.setGroupId("test");
        model.setArtifactId("app");
        model.setVersion("1");
        model.setBuild(new Build());
        MavenProject project = new MavenProject(model);
        project.setFile(directory.resolve("pom.xml").toFile());
        Resource resource = new Resource();
        resource.setDirectory(resources.toString());
        resource.setFiltering(filtering);
        project.getBuild().addResource(resource);
        return project;
    }

    private static MavenSession session(String greeting, String compressedOops, String terminal) {
        DefaultMavenExecutionRequest request = new DefaultMavenExecutionRequest();
        Properties user = new Properties();
        user.setProperty("greeting.text", greeting);
        request.setUserProperties(user);
        Properties system = new Properties();
        system.setProperty("java.vm.compressedOopsMode", compressedOops);
        system.setProperty("env.TERM_SESSION_ID", terminal);
        request.setSystemProperties(system);
        return new MavenSession(null, new DefaultRepositorySystemSession(), request, new DefaultMavenExecutionResult());
    }
}
