package org.treblereel.j2cl.plugin;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.model.PluginManagement;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.descriptor.MojoDescriptor;
import org.apache.maven.plugin.descriptor.Parameter;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.configuration.DefaultPlexusConfiguration;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.junit.jupiter.api.Test;
import org.treblereel.j2cl.plugin.WatchJ2clPluginMojo.WatchTarget;
import org.treblereel.j2cl.plugin.context.BuildContext;
import org.treblereel.j2cl.plugin.log.BuildLog;
import org.treblereel.j2cl.plugin.model.Dependency;
import org.treblereel.j2cl.plugin.model.ReactorDependency;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WatchProjectSelectionTest {
    private static final String GROUP = "org.treblereel.j2cl.plugin";
    private static final String ARTIFACT = "j2cl-maven-plugin";
    private static final String KEY = GROUP + ":" + ARTIFACT;

    @Test
    void skipsAggregatorAndManagedOnlyModulesInFavourOfApplication() {
        MavenProject root = project("root", "pom", false, true);
        MavenProject core = project("core", "jar", false, true);
        MavenProject showcase = project("showcase", "jar", true, false);

        assertEquals(List.of(showcase), WatchJ2clPluginMojo.findWatchApplications(List.of(root, core, showcase), KEY));
    }

    @Test
    void selectsEveryApplicationInReactorOrder() {
        MavenProject first = project("first", "jar", true, false);
        MavenProject second = project("second", "war", true, false);

        assertEquals(List.of(first, second), WatchJ2clPluginMojo.findWatchApplications(List.of(first, second), KEY));
    }

    @Test
    void ignoresPomProjectsThatDeclareThePlugin() {
        MavenProject parent = project("parent", "pom", true, false);

        assertEquals(List.of(), WatchJ2clPluginMojo.findWatchApplications(List.of(parent), KEY));
    }

    @Test
    void failsWhenTheReactorHasNoApplication() {
        MavenProject root = project("root", "pom", false, true);
        MavenProject core = project("core", "jar", false, true);

        MojoFailureException error = assertThrows(MojoFailureException.class,
                () -> WatchJ2clPluginMojo.selectWatchApplications(List.of(root, core), KEY));

        assertTrue(error.getMessage().contains("[root, core]"), error.getMessage());
        assertTrue(error.getMessage().contains("-pl"), error.getMessage());
    }

    @Test
    void failsForASingleAggregatorWithoutApplications() {
        MavenProject root = project("root", "pom", false, true);

        assertThrows(MojoFailureException.class,
                () -> WatchJ2clPluginMojo.selectWatchApplications(List.of(root), KEY));
    }

    @Test
    void watchesASingleModuleThatDoesNotDeclareThePlugin() throws Exception {
        MavenProject app = project("app", "jar", false, false);

        assertEquals(List.of(app), WatchJ2clPluginMojo.selectWatchApplications(List.of(app), KEY));
    }

    @Test
    void selectsDeclaringModulesWhenThereAreAny() throws Exception {
        MavenProject root = project("root", "pom", false, true);
        MavenProject showcase = project("showcase", "jar", true, false);

        assertEquals(List.of(showcase), WatchJ2clPluginMojo.selectWatchApplications(List.of(root, showcase), KEY));
    }

    @Test
    void usesPluginLevelConfigurationCompletedWithDefaults() throws Exception {
        MavenProject showcase = project("showcase", "jar", true, false);
        showcase.getPlugin(KEY).setConfiguration(config("initialScriptFilename", "showcase.js", "unknown", "x"));

        Xpp3Dom result = WatchJ2clPluginMojo.effectiveConfiguration(showcase, descriptor(), "default-cli");

        assertEquals("showcase.js", result.getChild("initialScriptFilename").getValue());
        assertEquals("BUNDLE", result.getChild("compilationLevel").getAttribute("default-value"));
        assertEquals("${j2cl.watch.compilationLevel}", result.getChild("watchCompilationLevel").getValue());
        assertNull(result.getChild("unknown"), "Parameters the goal does not have must be dropped");
    }

    @Test
    void prefersTheCommandLineExecutionConfiguration() throws Exception {
        MavenProject showcase = project("showcase", "jar", true, false);
        Plugin plugin = showcase.getPlugin(KEY);
        plugin.setConfiguration(config("initialScriptFilename", "plugin.js"));
        PluginExecution cli = new PluginExecution();
        cli.setId("default-cli");
        cli.setConfiguration(config("initialScriptFilename", "cli.js"));
        plugin.addExecution(cli);

        Xpp3Dom result = WatchJ2clPluginMojo.effectiveConfiguration(showcase, descriptor(), "default-cli");

        assertEquals("cli.js", result.getChild("initialScriptFilename").getValue());
    }

    @Test
    void rebuildsOnlyApplicationsThatDependOnTheChangedModule() {
        ReactorDependency lib = module("lib", Path.of("lib/src"), List.of());
        ReactorDependency other = module("other", Path.of("other/src"), List.of());
        WatchTarget first = new WatchTarget(module("first", Path.of("first/src"), List.of(lib)), null);
        WatchTarget second = new WatchTarget(module("second", Path.of("second/src"), List.of(other)), null);
        List<String> rebuilt = new ArrayList<>();
        WatchJ2clPluginMojo mojo = new WatchJ2clPluginMojo() {
            @Override
            void rebuild(ReactorDependency project, BuildContext context, BuildLog log, Set<String> changed) {
                rebuilt.add(project.key());
            }
        };

        mojo.rebuild(List.of(first, second), LOG, Set.of(Path.of("lib/src/A.java").toAbsolutePath().toString()));

        assertEquals(List.of("first"), rebuilt);
    }

    private static ReactorDependency module(String key, Path source, List<Dependency> dependencies) {
        MavenProject project = new MavenProject();
        project.setArtifactId(key);
        return new ReactorDependency(project, null) {
            public String key() { return key; }
            public Collection<Dependency> getDependencies() { return dependencies; }
            public List<Path> getWatchSourcePaths() { return List.of(source.toAbsolutePath()); }
            public List<MavenProject> getResourceProjects() { return List.of(); }
        };
    }

    private static MojoDescriptor descriptor() throws Exception {
        PluginDescriptor pluginDescriptor = new PluginDescriptor();
        pluginDescriptor.setGroupId(GROUP);
        pluginDescriptor.setArtifactId(ARTIFACT);
        MojoDescriptor descriptor = new MojoDescriptor();
        descriptor.setPluginDescriptor(pluginDescriptor);
        DefaultPlexusConfiguration defaults = new DefaultPlexusConfiguration("configuration");
        for (String name : List.of("initialScriptFilename", "compilationLevel", "watchCompilationLevel")) {
            Parameter parameter = new Parameter();
            parameter.setName(name);
            parameter.setType("java.lang.String");
            descriptor.addParameter(parameter);
        }
        defaults.addChild("initialScriptFilename", "${project.artifactId}/${project.artifactId}.js");
        DefaultPlexusConfiguration compilationLevel = new DefaultPlexusConfiguration("compilationLevel", "${compilationLevel}");
        compilationLevel.setAttribute("default-value", "BUNDLE");
        defaults.addChild(compilationLevel);
        defaults.addChild("watchCompilationLevel", "${j2cl.watch.compilationLevel}");
        descriptor.setMojoConfiguration(defaults);
        return descriptor;
    }

    private static Xpp3Dom config(String... nameValues) {
        Xpp3Dom configuration = new Xpp3Dom("configuration");
        for (int i = 0; i < nameValues.length; i += 2) {
            Xpp3Dom child = new Xpp3Dom(nameValues[i]);
            child.setValue(nameValues[i + 1]);
            configuration.addChild(child);
        }
        return configuration;
    }

    private static MavenProject project(String artifactId, String packaging, boolean declared, boolean managed) {
        Model model = new Model();
        model.setGroupId("test");
        model.setArtifactId(artifactId);
        model.setPackaging(packaging);
        Build build = new Build();
        if (declared) build.addPlugin(plugin());
        if (managed) {
            PluginManagement management = new PluginManagement();
            management.addPlugin(plugin());
            build.setPluginManagement(management);
        }
        model.setBuild(build);
        return new MavenProject(model);
    }

    private static Plugin plugin() {
        Plugin plugin = new Plugin();
        plugin.setGroupId(GROUP);
        plugin.setArtifactId(ARTIFACT);
        return plugin;
    }

    private static final BuildLog LOG = (BuildLog) Proxy.newProxyInstance(BuildLog.class.getClassLoader(),
            new Class<?>[]{BuildLog.class}, (proxy, method, args) -> null);
}
