package org.treblereel.j2cl.plugin;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.logging.Level;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import com.google.common.io.CharStreams;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.google.javascript.jscomp.CompilationLevel;
import com.google.javascript.jscomp.Compiler;
import com.google.javascript.jscomp.CompilerOptions;
import com.google.javascript.jscomp.DependencyOptions;
import com.google.javascript.jscomp.JSChunk;
import com.google.javascript.jscomp.JSError;
import com.google.javascript.jscomp.Result;
import com.google.javascript.jscomp.SourceFile;
import com.google.javascript.rhino.StaticSourceFile;
import com.sun.net.httpserver.HttpServer;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.htmlunit.BrowserVersion;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.htmlunit.HtmlUnitDriver;
import org.openqa.selenium.logging.LogType;
import org.openqa.selenium.logging.LoggingPreferences;
import org.openqa.selenium.support.ui.FluentWait;
import org.treblereel.j2cl.plugin.config.BuildConfig;
import org.treblereel.j2cl.plugin.context.ArtifactResolver;
import org.treblereel.j2cl.plugin.context.BuildContext;
import org.treblereel.j2cl.plugin.context.ReactorCacheInvalidation;
import org.treblereel.j2cl.plugin.log.BuildLog;
import org.treblereel.j2cl.plugin.log.MavenBuildLog;
import org.treblereel.j2cl.plugin.model.Dependency;
import org.treblereel.j2cl.plugin.model.JarDependency;
import org.treblereel.j2cl.plugin.model.ReactorDependency;
import org.treblereel.j2cl.plugin.model.TestReactorDependency;
import org.treblereel.j2cl.plugin.task.OutputTypes;
import org.treblereel.j2cl.plugin.task.TaskInput;
import org.treblereel.j2cl.plugin.task.TaskInputFactory;
import org.treblereel.j2cl.plugin.tools.AptPath;
import org.treblereel.j2cl.plugin.tools.ClosureCompiler;
import org.treblereel.j2cl.plugin.tools.ClosureCompilerWarningsGuard;
import org.treblereel.j2cl.plugin.tools.JavacInternals;
import org.treblereel.j2cl.plugin.tools.ServiceFileReader;
import org.treblereel.j2cl.plugin.utils.FileUtils;
import org.treblereel.j2cl.plugin.xbt.XtbResolver;

@Mojo(
        name = "test",
        defaultPhase = LifecyclePhase.TEST,
        requiresDependencyResolution = ResolutionScope.TEST
)
public class TestJ2clPluginMojo extends AbstractJ2clPluginMojo {

    @Parameter(defaultValue = "SIMPLE_OPTIMIZATIONS", property = "compilationLevel")
    protected String compilationLevel;

    @Parameter(defaultValue = "${project.build.directory}/${project.build.finalName}-test", required = true)
    protected String webappDirectory;

    @Parameter(defaultValue = "${project.artifactId}/test.js", required = true)
    protected String initialScriptFilename;

    @Parameter(property = "skipTests", defaultValue = "false")
    protected boolean skipTests;

    @Parameter(property = "maven.test.skip", defaultValue = "false")
    protected boolean skip;

    @Parameter(defaultValue = "htmlunit")
    protected String webdriver;

    @Parameter(defaultValue = "true")
    protected boolean checkAssertions;

    @Parameter(defaultValue = "60", property = "j2cl.test.timeout")
    protected int testTimeout;

    @Parameter(defaultValue = "ECMASCRIPT5", property = "languageOut")
    protected String languageOut;

    /**
     * Compile all tests in one Closure run, emitting a shared chunk plus one small chunk per test,
     * instead of one full Closure compilation per test class. Set to {@code false} to fall back to
     * per-test compilation.
     */
    @Parameter(defaultValue = "true", property = "j2cl.test.chunks")
    protected boolean testChunks;

    private static final PathMatcher JS_SOURCES = p -> p.getFileName().toString().endsWith(".js");
    private static final PathMatcher NATIVE_JS = p -> p.getFileName().toString().endsWith(".native.js");
    private static final PathMatcher EXTERNS_JS = p -> p.getFileName().toString().endsWith(".externs.js");
    private static final Path META_INF = Paths.get("META-INF");
    private static final Path META_INF_EXTERNS = META_INF.resolve("externs");
    private static final PathMatcher IN_META_INF = path -> path.startsWith(META_INF);
    private static final PathMatcher EXTERNS = path -> path.startsWith(META_INF_EXTERNS)
            || EXTERNS_JS.matches(path);

    private static final Path PUBLIC = Paths.get("public");
    /** Static resources, published as they are: a {@code .js} file among them is not a Closure input. */
    private static final PathMatcher IN_PUBLIC = path ->
            StreamSupport.stream(path.spliterator(), false).anyMatch(PUBLIC::equals);

    private static final PathMatcher PLAIN_JS_SOURCES = path -> {
        if (IN_META_INF.matches(path) || IN_PUBLIC.matches(path)) return false;
        return JS_SOURCES.matches(path) && !NATIVE_JS.matches(path) && !EXTERNS_JS.matches(path);
    };

    @Override
    protected void process(ReactorDependency project, BuildContext buildContext, BuildLog buildLog) {
        throw new UnsupportedOperationException("TestJ2clPluginMojo uses its own execute() flow");
    }

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        if (skip) {
            getLog().info("Tests are skipped (maven.test.skip=true)");
            return;
        }
        JavacInternals.openToPlugin();

        TaskInput.clearCache();

        BuildLog buildLog = new MavenBuildLog(this);

        try {
            Files.createDirectories(Paths.get(webappDirectory));
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to create test webappDirectory " + webappDirectory, e);
        }

        Map<String, String> failedTests = new HashMap<>();

        // --- Build artifact resolver (same as parent) ---
        Map<String, Artifact> defaultDependencyReplacement = new HashMap<>();
        defaultDependencyReplacement.put("com.google.jsinterop:base", new DefaultArtifact(
                "org.kie.j2cl.tools.jsinterop", "jsinterop-base", "1.1.1",
                "compile", "jar", null, new DefaultArtifactHandler()
        ));
        defaultDependencyReplacement.put("org.gwtproject:gwt-user", null);
        defaultDependencyReplacement.put("org.gwtproject:gwt-dev", null);
        defaultDependencyReplacement.put("org.gwtproject:gwt-servlet", null);
        defaultDependencyReplacement.put("com.google.gwt:gwt-user", null);
        defaultDependencyReplacement.put("com.google.gwt:gwt-dev", null);
        defaultDependencyReplacement.put("com.google.gwt:gwt-servlet", null);
        // jsinterop-base depends on the J2CL runtime it was built with; the plugin supplies its own.
        defaultDependencyReplacement.put("org.kie.j2cl.tools:jre", null);
        defaultDependencyReplacement.put("org.kie.j2cl.tools:gwt-internal-annotations", null);

        ArtifactResolver artifactResolver = new ArtifactResolver(
                project, repoSystem, remoteRepos, repoSession, session,
                projectBuilder, defaultDependencyReplacement, buildLog,
                "IGNORE_MAVEN".equalsIgnoreCase(annotationProcessorMode)
        );

        // --- Assemble test classpath (includes junit-processor, junit-runtime, junit-annotations) ---
        File junitProcessorJar = getFileWithMavenCoords("org.treblereel.j2cl:junit-processor:" + getJ2clVersion());
        File junitRuntimeJar = getFileWithMavenCoords(runtime);
        File junitAnnotationsJar = getFileWithMavenCoords(junitAnnotations);
        File junitEmulJar = getFileWithMavenCoords(junitEmul);
        File gwttestcaseEmulJar = getFileWithMavenCoords(gwttestcaseEmul);
        Artifact junitEmulSources = getMavenArtifactWithCoords(sourcesCoordinates(junitEmul));
        Artifact gwttestcaseEmulSources = getMavenArtifactWithCoords(sourcesCoordinates(gwttestcaseEmul));

        boolean isWasm = "WASM".equalsIgnoreCase(backend);

        List<File> extraClasspath = Arrays.asList(
                getFileWithMavenCoords(isWasm ? jreWasmJar : jreJar),
                getFileWithMavenCoords(jsinteropAnnotationsJar),
                getFileWithMavenCoords(internalAnnotationsJar),
                getFileWithMavenCoords(jsinteropBaseJar),
                getFileWithMavenCoords(jspecify),
                junitProcessorJar,
                junitRuntimeJar,
                junitAnnotationsJar,
                junitEmulJar,
                gwttestcaseEmulJar
        );

        List<Artifact> extraJsZips;
        if (isWasm) {
            extraJsZips = Arrays.asList(
                    getMavenArtifactWithCoords(bootstrapJsZip),
                    getMavenArtifactWithCoords(testJsZip),
                    getMavenArtifactWithCoords(jreWasmJsZip),
                    getMavenArtifactWithCoords(jreJsZip),
                    getMavenArtifactWithCoords(runtimeJsZip)
            );
        } else {
            extraJsZips = Arrays.asList(
                    getMavenArtifactWithCoords(testJsZip),
                    getMavenArtifactWithCoords(bootstrapJsZip),
                    getMavenArtifactWithCoords(jreJsZip),
                    getMavenArtifactWithCoords(runtimeJsZip)
            );
        }

        // --- Create APT path for junit-processor ---
        List<AptPath> testProcessors;
        try {
            testProcessors = List.of(
                    new AptPath(junitProcessorJar,
                            new ArrayList<>(ServiceFileReader.readProcessors(junitProcessorJar.toPath()))),
                    new AptPath(junitEmulJar, List.of()),
                    new AptPath(gwttestcaseEmulJar, List.of())
            );
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to read junit-processor service file", e);
        }

        annotationProcessorsArgs.put("testPlatform", isWasm ? "WASM" : "CLOSURE");

        File bootstrapClasspath = getFileWithMavenCoords(isWasm ? this.bootstrapClasspathWasm : this.bootstrapClasspath);

        List<String> testWasmEntryPoints = isWasm ? List.of(".*_Adapter#.*") : wasmEntryPoints;

        File wasmJreJsZip = isWasm ? getFileWithMavenCoords(this.jreWasmJsZip) : null;

        BuildConfig buildConfig = new BuildConfig(
                extraClasspath, extraJsZips, bootstrapClasspath,
                initialScriptFilename, webappDirectory, compilationLevel,
                defines, rewritePolyfills, translationsFile, enableSourcemaps,
                languageOut, checkAssertions, env,
                annotationProcessorsArgs, testProcessors,
                backend, testWasmEntryPoints, wasmJreJsZip
        );

        try (BuildContext testBuildContext = new BuildContext(
                project, buildConfig, artifactResolver,
                new org.apache.maven.plugin.PluginParameterExpressionEvaluator(session, mojoExecution)
        )) {

        if ("IGNORE_MAVEN".equalsIgnoreCase(annotationProcessorMode)) {
            testBuildContext.setIgnoreMavenAnnotationProcessors(true);
        }
        configureSharedCache(testBuildContext, buildLog);

        // --- Phase 1: Test Compilation and Discovery ---
        buildLog.info("Phase 1: Compiling test sources and discovering tests...");

        ReactorDependency mainDep = new ReactorDependency(project, artifactResolver);

        // IGNORE_MAVEN consumes the outputs of Maven's processors instead of running them again.
        TestReactorDependency testDep = new TestReactorDependency(project, artifactResolver, mainDep,
                "IGNORE_MAVEN".equalsIgnoreCase(annotationProcessorMode));
        // The emulation JARs are compiler classpath entries, but their Java sources must also be task dependencies
        // so Closure and WASM receive the org.junit.Assert and junit.framework.TestCase implementations.
        testDep.addDependency(new JarDependency(junitEmulSources, artifactResolver));
        testDep.addDependency(new JarDependency(gwttestcaseEmulSources, artifactResolver));

        if (testDep.getSourcePaths().isEmpty()) {
            buildLog.info("No test sources found, skipping test execution");
            return;
        }

        ReactorCacheInvalidation.invalidate(testDep, testBuildContext);
        try {
            if (isWasm) {
                TaskInputFactory.create(testDep, testBuildContext, OutputTypes.WASM_OPTIMIZED, buildLog)
                        .runTask().join();
            } else {
                TaskInputFactory.create(testDep, testBuildContext, OutputTypes.TRANSPILED_JS, buildLog)
                        .runTask().join();
            }
        } catch (Exception e) {
            throw new MojoExecutionException("Failed to compile test sources", e);
        }

        // Read test_summary.json from bytecode output
        Path bytecodeOutput = testBuildContext.getOutputDirectory()
                .resolve(testDep.key()).resolve("bytecode");
        Path testSummaryFile = bytecodeOutput.resolve("test_summary.json");

        if (!Files.exists(testSummaryFile)) {
            buildLog.info("No test_summary.json found — no @J2clTestInput tests discovered");
            return;
        }

        final String[] generatedTests;
        try (Reader reader = new BufferedReader(new FileReader(testSummaryFile.toFile()))) {
            generatedTests = new Gson()
                    .<Map<String, String[]>>fromJson(reader, new TypeToken<Map<String, String[]>>() {}.getType())
                    .get("tests");
        } catch (IOException ex) {
            throw new MojoExecutionException("Error reading test_summary.json", ex);
        }

        if (generatedTests == null || generatedTests.length == 0) {
            buildLog.info("No tests found in test_summary.json");
            return;
        }

        buildLog.info("Discovered " + generatedTests.length + " test(s)");

        // --- Phase 2: Per-test compilation ---
        buildLog.info("Phase 2: Compiling individual tests...");

        Path outputDir = testBuildContext.getOutputDirectory();
        List<Dependency> allDeps = flattenDependencies(testDep);

        if (isWasm) {
            compileWasmTests(testDep, testBuildContext, buildLog, buildConfig,
                    generatedTests, bytecodeOutput, outputDir);
        } else {
            compileClosureTests(testDep, testBuildContext, buildLog, buildConfig,
                    generatedTests, bytecodeOutput, outputDir, allDeps);
        }

        // --- Phase 3: Test Execution ---
        if (skipTests) {
            buildLog.info("Tests compiled but execution skipped (skipTests=true)");
            return;
        }

        buildLog.info("Phase 3: Running tests...");
        try {
            Path scripts = Paths.get(webappDirectory).resolve(initialScriptFilename).getParent();
            copyPublicResources(outputDir, testDep, allDeps, scripts != null ? scripts : Paths.get(webappDirectory));
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to publish static resources for tests", e);
        }

        HttpServer server = null;
        WebDriver driver = null;
        try {
            server = TestHttpServer.create(Paths.get(webappDirectory));
            server.start();
            int port = server.getAddress().getPort();

            driver = createBrowser();

            for (String generatedTest : generatedTests) {
                String testFilePathWithoutSuffix = generatedTest.substring(0, generatedTest.length() - 3);
                String testClass = testFilePathWithoutSuffix.replace("/", ".");
                String testScriptFilename = initialScriptFilename.substring(0, initialScriptFilename.lastIndexOf(".js"))
                        + "-" + testClass + ".js";

                Path outputJsPath = Paths.get(webappDirectory).resolve(testScriptFilename);
                Path htmlPath = outputJsPath.resolveSibling(
                        outputJsPath.getFileName().toString().replace(".js", ".html"));

                requireTestArtifact(htmlPath, testClass);
                requireTestArtifact(outputJsPath, testClass);

                Path relativePath = Paths.get(webappDirectory).relativize(htmlPath);
                String url = "http://127.0.0.1:" + port + "/" + relativePath.toString().replace(File.separator, "/");

                buildLog.info("Test started: " + testClass);
                buildLog.info("Fetching " + url);

                try {
                    resetBrowser(driver);
                    driver.get(url);

                    new FluentWait<>(driver)
                            .withTimeout(Duration.ofSeconds(testTimeout))
                            .withMessage("Test failed to finish before timeout: " + testClass)
                            .pollingEvery(Duration.ofMillis(100))
                            .until(TestJ2clPluginMojo::isFinished);

                    if (!isSuccess(driver)) {
                        analyzeLog(driver, buildLog);
                        failedTests.put(testClass, generatedTest);
                        buildLog.error("Test failed: " + testClass + testCounts(driver));
                    } else {
                        buildLog.info("Test passed: " + testClass + testCounts(driver));
                    }
                } catch (Exception ex) {
                    failedTests.put(testClass, generatedTest);
                    analyzeLog(driver, buildLog);
                    buildLog.error("Test failed: " + testClass);
                    buildLog.error(cleanForMavenLog(ex.getMessage()));
                }
            }
        } catch (Exception e) {
            throw new MojoExecutionException("Failed to run tests", e);
        } finally {
            if (server != null) {
                server.stop(0);
            }
            if (driver != null) {
                driver.quit();
            }
        }

        if (failedTests.isEmpty()) {
            buildLog.info("All tests passed successfully!");
        } else {
            failedTests.forEach((name, file) ->
                    buildLog.error(String.format("Test %s failed", name)));
            throw new MojoFailureException("At least one test failed");
        }
        } // try (testBuildContext)
    }

    static void requireTestArtifact(Path file, String testClass) throws MojoExecutionException {
        if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
            throw new MojoExecutionException("Required artifact for discovered test " + testClass
                    + " is missing or unreadable: " + file);
        }
    }

    private List<SourceFile> collectJsSources(Path outputDir, TestReactorDependency testDep,
                                               List<Dependency> allDeps, Path testSuiteDir,
                                               BuildConfig config) throws IOException {
        List<SourceFile> inputs = new ArrayList<>();

        // Build set of dependency keys whose unzipped JS overlaps with jsZips.
        // runtimeJsZip's JS overlaps with junit-runtime's unzipped JS.
        Set<String> jsZipCoveredKeys = new HashSet<>();
        for (Dependency dep : allDeps) {
            if ("junit-runtime".equals(dep.artifactId())) {
                jsZipCoveredKeys.add(dep.key());
            }
        }

        // Test suite .js file
        collectJsFromDirectory(testSuiteDir, inputs);

        // Test project's transpiled JS and unzipped sources
        collectJsFromOutputDir(outputDir, testDep.key(), "transpiled_js", inputs);
        collectJsFromOutputDir(outputDir, testDep.key(), "unzipped", inputs);

        // All dependencies' transpiled JS and unzipped sources.
        // Skip unzipped JS for deps covered by jsZips to avoid duplicate modules.
        for (Dependency dep : allDeps) {
            collectJsFromOutputDir(outputDir, dep.key(), "transpiled_js", inputs);
            if (!jsZipCoveredKeys.contains(dep.key())) {
                collectJsFromOutputDir(outputDir, dep.key(), "unzipped", inputs);
            }
        }

        // jsZips provide pre-compiled JS (jre runtime, bootstrap, junit-runtime, closure-test)
        for (File jsZip : config.getJsZip()) {
            inputs.addAll(FileUtils.readJsZip(jsZip.toPath(), Charset.defaultCharset()));
        }

        return inputs;
    }

    /**
     * Publishes the static resources of the tested module and of its dependencies next to the test pages, as the
     * build goal publishes them next to the application script, so that a test can fetch them.
     */
    private void copyPublicResources(Path outputDir, TestReactorDependency testDep, List<Dependency> allDeps,
                                     Path target) throws IOException {
        List<String> keys = new ArrayList<>();
        keys.add(testDep.key());
        allDeps.forEach(dep -> keys.add(dep.key()));
        for (String key : keys) {
            Path unzipped = outputDir.resolve(key).resolve("unzipped");
            if (!Files.isDirectory(unzipped)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(unzipped)) {
                for (Path file : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                    Path published = publicResourcePath(unzipped.relativize(file));
                    if (published != null) {
                        Path copy = target.resolve(published.toString());
                        Files.createDirectories(copy.getParent());
                        Files.copy(file, copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
    }

    /**
     * Returns where a file of a module is published, relative to the scripts: what follows its {@code public}
     * directory or {@code META-INF/resources}; {@code null} for a file that is not a static resource.
     */
    static Path publicResourcePath(Path path) {
        for (int i = 0; i < path.getNameCount() - 1; i++) {
            if (PUBLIC.equals(path.getName(i))) {
                return path.subpath(i + 1, path.getNameCount());
            }
        }
        Path resources = META_INF.resolve("resources");
        if (path.startsWith(resources) && path.getNameCount() > resources.getNameCount()) {
            return path.subpath(resources.getNameCount(), path.getNameCount());
        }
        return null;
    }

    private void collectJsFromOutputDir(Path outputDir, String depKey, String outputType,
                                         List<SourceFile> inputs) throws IOException {
        Path dir = outputDir.resolve(depKey).resolve(outputType);
        if (Files.exists(dir)) {
            collectJsFromDirectory(dir, inputs);
        }
    }

    private void collectJsFromDirectory(Path dir, List<SourceFile> inputs) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> {
                        Path rel = dir.relativize(p);
                        return PLAIN_JS_SOURCES.matches(rel);
                    })
                    .forEach(p -> inputs.add(SourceFile.fromFile(p.toString())));
        }
    }

    private void compileClosureTests(TestReactorDependency testDep, BuildContext testBuildContext,
                                      BuildLog buildLog, BuildConfig buildConfig,
                                      String[] generatedTests, Path bytecodeOutput,
                                      Path outputDir, List<Dependency> allDeps) throws MojoExecutionException {
        try {
            var depFutures = allDeps.stream()
                    .map(dep -> TaskInputFactory.create(dep, testBuildContext, OutputTypes.TRANSPILED_JS, buildLog).runTask())
                    .toList();
            for (var future : depFutures) {
                future.join();
            }
        } catch (Exception e) {
            throw new MojoExecutionException("Failed to transpile test dependencies", e);
        }

        if (testChunks) {
            compileClosureTestsChunked(testDep, buildLog, buildConfig, generatedTests, bytecodeOutput, outputDir, allDeps);
            return;
        }

        for (String generatedTest : generatedTests) {
            String testFilePathWithoutSuffix = generatedTest.substring(0, generatedTest.length() - 3);
            String testClass = testFilePathWithoutSuffix.replace("/", ".");

            buildLog.info("Compiling test: " + testClass);

            Path testSuiteFile = bytecodeOutput.resolve(testFilePathWithoutSuffix + ".testsuite");
            requireTestArtifact(testSuiteFile, testClass);

            try {
                Path tmpDir = Files.createTempDirectory("j2cl-test-" + testClass);
                Path testJsFile = tmpDir.resolve(testFilePathWithoutSuffix + ".js");
                Files.createDirectories(testJsFile.getParent());
                Files.copy(testSuiteFile, testJsFile);

                String testScriptFilename = initialScriptFilename.substring(0, initialScriptFilename.lastIndexOf(".js"))
                        + "-" + testClass + ".js";

                List<SourceFile> inputs = collectJsSources(outputDir, testDep, allDeps, tmpDir, buildConfig);
                List<SourceFile> externs = loadExterns();
                collectDependencyExterns(outputDir, testDep, allDeps, externs);
                CompilerOptions options = createClosureOptions(testScriptFilename);

                Compiler compiler = new ClosureCompiler();
                Result result = compiler.compile(externs, inputs, options);

                if (!result.success) {
                    for (JSError e : result.errors) {
                        buildLog.error(e.toString());
                    }
                    throw new MojoExecutionException("Closure compilation failed for test: " + testClass);
                }

                Path outputJsPath = Paths.get(webappDirectory).resolve(testScriptFilename);
                Files.createDirectories(outputJsPath.getParent());
                Files.writeString(outputJsPath, compiler.toSource(), StandardCharsets.UTF_8);

                generateTestHtml(outputJsPath, testScriptFilename);

            } catch (IOException e) {
                throw new MojoExecutionException("Failed to compile test: " + testClass, e);
            }
        }
    }

    /**
     * Compiles every test in a single Closure run: one shared chunk with all common code and one
     * small chunk per test that only starts that test's suite. Each test page loads both scripts.
     */
    private void compileClosureTestsChunked(TestReactorDependency testDep, BuildLog buildLog, BuildConfig buildConfig,
                                            String[] generatedTests, Path bytecodeOutput,
                                            Path outputDir, List<Dependency> allDeps) throws MojoExecutionException {
        String base = initialScriptFilename.substring(0, initialScriptFilename.lastIndexOf(".js"));
        String commonScriptFilename = base + "-common.js";
        long started = System.nanoTime();
        Path workDir = null;
        try {
            workDir = Files.createTempDirectory("j2cl-test-chunks");
            Path emptyDir = Files.createDirectories(workDir.resolve("common"));
            Path suitesDir = Files.createDirectories(workDir.resolve("suites"));

            JSChunk common = new JSChunk("common");
            for (SourceFile input : collectJsSources(outputDir, testDep, allDeps, emptyDir, buildConfig)) {
                common.add(input);
            }

            List<JSChunk> chunks = new ArrayList<>();
            chunks.add(common);
            Map<JSChunk, String> chunkToTestClass = new java.util.LinkedHashMap<>();
            for (String generatedTest : generatedTests) {
                String testFilePathWithoutSuffix = generatedTest.substring(0, generatedTest.length() - 3);
                String testClass = testFilePathWithoutSuffix.replace("/", ".");
                Path testSuiteFile = bytecodeOutput.resolve(testFilePathWithoutSuffix + ".testsuite");
                requireTestArtifact(testSuiteFile, testClass);
                Path testJsFile = suitesDir.resolve(testFilePathWithoutSuffix + ".js");
                Files.createDirectories(testJsFile.getParent());
                Files.copy(testSuiteFile, testJsFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);

                JSChunk chunk = new JSChunk("test" + chunkToTestClass.size());
                chunk.add(SourceFile.fromFile(testJsFile.toString()));
                chunk.addDependency(common);
                chunks.add(chunk);
                chunkToTestClass.put(chunk, testClass);
            }

            List<SourceFile> externs = loadExterns();
            collectDependencyExterns(outputDir, testDep, allDeps, externs);
            CompilerOptions options = createClosureOptions(commonScriptFilename);

            buildLog.info("Compiling " + generatedTests.length + " test(s) in one Closure run");
            Compiler compiler = new ClosureCompiler();
            Result result = compiler.compileChunks(externs, chunks, options);
            if (!result.success) {
                for (JSError e : result.errors) {
                    buildLog.error(e.toString());
                }
                throw new MojoExecutionException("Closure compilation of tests failed");
            }

            Path webapp = Paths.get(webappDirectory);
            Path commonPath = webapp.resolve(commonScriptFilename);
            Files.createDirectories(commonPath.getParent());
            Files.writeString(commonPath, compiler.toSource(common), StandardCharsets.UTF_8);
            String commonName = commonPath.getFileName().toString();

            for (Map.Entry<JSChunk, String> entry : chunkToTestClass.entrySet()) {
                Path outputJsPath = webapp.resolve(base + "-" + entry.getValue() + ".js");
                Files.createDirectories(outputJsPath.getParent());
                Files.writeString(outputJsPath, compiler.toSource(entry.getKey()), StandardCharsets.UTF_8);
                generateTestHtml(outputJsPath, List.of(commonName, outputJsPath.getFileName().toString()));
            }
            buildLog.info(String.format("Compiled %d test(s) in %.1fs",
                    generatedTests.length, (System.nanoTime() - started) / 1e9));
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to compile tests", e);
        } finally {
            if (workDir != null) {
                FileUtils.deleteDirectoryRecursive(workDir);
            }
        }
    }

    private void compileWasmTests(TestReactorDependency testDep, BuildContext testBuildContext,
                                   BuildLog buildLog, BuildConfig buildConfig,
                                   String[] generatedTests, Path bytecodeOutput,
                                   Path outputDir) throws MojoExecutionException {
        String baseName = testBuildContext.getConfig().initialScriptFilename().replace(".js", "");

        Path wasmOptimizedDir = outputDir.resolve(testDep.key()).resolve("wasm_optimized");
        Path wasmFile = wasmOptimizedDir.resolve(baseName + ".wasm");

        if (!Files.exists(wasmFile)) {
            throw new MojoExecutionException("WASM output not found: " + wasmFile);
        }

        try {
            Path wasmOutputDir = Paths.get(webappDirectory);
            Path targetWasm = wasmOutputDir.resolve(baseName + ".wasm");
            Files.createDirectories(targetWasm.getParent());
            Files.copy(wasmFile, targetWasm, java.nio.file.StandardCopyOption.REPLACE_EXISTING);

            Path sourceMap = wasmOptimizedDir.resolve(baseName + ".wasm.map");
            if (Files.exists(sourceMap)) {
                Files.copy(sourceMap, wasmOutputDir.resolve(baseName + ".wasm.map"),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to copy WASM output", e);
        }

        String wasmRelativePath = Paths.get(baseName).getFileName() + ".wasm";
        String wasmModuleName = "test.wasm.module";

        for (String generatedTest : generatedTests) {
            String testFilePathWithoutSuffix = generatedTest.substring(0, generatedTest.length() - 3);
            String testClass = testFilePathWithoutSuffix.replace("/", ".");

            buildLog.info("Compiling WASM test harness: " + testClass);

            Path testSuiteFile = bytecodeOutput.resolve(testFilePathWithoutSuffix + ".testsuite");
            requireTestArtifact(testSuiteFile, testClass);

            try {
                Path tmpDir = Files.createTempDirectory("j2cl-wasm-test-" + testClass);

                String testSuiteContent = Files.readString(testSuiteFile, StandardCharsets.UTF_8);
                testSuiteContent = testSuiteContent.replace("REPLACEMENT_MODULE_NAME_PLACEHOLDER", wasmModuleName);
                testSuiteContent = testSuiteContent.replace("REPLACEMENT_BUILD_PATH_PLACEHOLDER", wasmRelativePath);

                Path testJsFile = tmpDir.resolve(testFilePathWithoutSuffix + ".js");
                Files.createDirectories(testJsFile.getParent());
                Files.writeString(testJsFile, testSuiteContent, StandardCharsets.UTF_8);

                Path importsJsTxt = outputDir.resolve(testDep.key()).resolve("wasm_bundled").resolve("imports.js.txt");
                String importsContent = Files.exists(importsJsTxt)
                        ? Files.readString(importsJsTxt, StandardCharsets.UTF_8) : "";

                Path wasmLoaderFile = tmpDir.resolve("wasm_module_loader.js");
                Files.writeString(wasmLoaderFile, generateWasmModuleLoaderJs(wasmModuleName, importsContent), StandardCharsets.UTF_8);

                String testScriptFilename = initialScriptFilename.substring(0, initialScriptFilename.lastIndexOf(".js"))
                        + "-" + testClass + ".js";

                List<SourceFile> inputs = new ArrayList<>();
                collectJsFromDirectory(tmpDir, inputs);
                for (File jsZip : buildConfig.getJsZip()) {
                    inputs.addAll(FileUtils.readJsZip(jsZip.toPath(), Charset.defaultCharset()));
                }

                List<SourceFile> externs = loadExterns();
                CompilerOptions options = createWasmTestClosureOptions(testScriptFilename);

                Compiler compiler = new ClosureCompiler();
                Result result = compiler.compile(externs, inputs, options);

                if (!result.success) {
                    for (JSError e : result.errors) {
                        buildLog.error(e.toString());
                    }
                    throw new MojoExecutionException("Closure compilation failed for WASM test: " + testClass);
                }

                Path outputJsPath = Paths.get(webappDirectory).resolve(testScriptFilename);
                Files.createDirectories(outputJsPath.getParent());
                Files.writeString(outputJsPath, compiler.toSource(), StandardCharsets.UTF_8);

                generateTestHtml(outputJsPath, testScriptFilename);

            } catch (IOException e) {
                throw new MojoExecutionException("Failed to compile WASM test: " + testClass, e);
            }
        }
    }

    private String generateWasmModuleLoaderJs(String moduleName, String importsJsContent) {
        return "goog.module('" + moduleName + "');\n"
                + "\n"
                + importsJsContent + "\n"
                + "\n"
                + "const options = { 'builtins': ['js-string'], 'importedStringConstants': \"'\" };\n"
                + "\n"
                + "async function instantiateStreaming(urlOrResponse) {\n"
                + "  const response = typeof urlOrResponse == 'string' ? fetch(urlOrResponse) : urlOrResponse;\n"
                + "  const {instance} = await WebAssembly.instantiateStreaming(response, getImports(), options);\n"
                + "  return instance;\n"
                + "}\n"
                + "\n"
                + "exports = {instantiateStreaming};\n";
    }

    private List<SourceFile> loadExterns() throws MojoExecutionException {
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("externs.zip")) {
            if (is == null) {
                throw new MojoExecutionException("Failed to find externs.zip on classpath");
            }
            List<SourceFile> externs = new ArrayList<>();
            try (ZipInputStream zis = new ZipInputStream(is, Charset.defaultCharset())) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (!entry.getName().endsWith(".js")) continue;
                    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                    byte[] tmp = new byte[4096];
                    int n;
                    while ((n = zis.read(tmp)) != -1) buffer.write(tmp, 0, n);
                    externs.add(SourceFile.fromCode(entry.getName(), buffer.toString(StandardCharsets.UTF_8),
                            StaticSourceFile.SourceKind.EXTERN));
                }
            }
            return externs;
        } catch (IOException e) {
            throw new MojoExecutionException("Failed to load externs", e);
        }
    }

    private void collectDependencyExterns(Path outputDir, TestReactorDependency testDep,
                                          List<Dependency> allDeps, List<SourceFile> externs) throws IOException {
        collectExternsFromOutputDir(outputDir, testDep.key(), externs);
        for (Dependency dependency : allDeps) {
            collectExternsFromOutputDir(outputDir, dependency.key(), externs);
        }
    }

    private void collectExternsFromOutputDir(Path outputDir, String dependencyKey,
                                             List<SourceFile> externs) throws IOException {
        Path dir = outputDir.resolve(dependencyKey).resolve("unzipped");
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.filter(Files::isRegularFile)
                    .filter(path -> EXTERNS.matches(dir.relativize(path)))
                    .forEach(path -> externs.add(SourceFile.fromFile(path.toString())));
        }
    }

    private static String sourcesCoordinates(String coordinates) {
        org.eclipse.aether.artifact.Artifact artifact =
                new org.eclipse.aether.artifact.DefaultArtifact(coordinates);
        return String.format("%s:%s:jar:sources:%s",
                artifact.getGroupId(), artifact.getArtifactId(), artifact.getVersion());
    }

    private CompilerOptions createClosureOptions(String scriptFilename) {
        CompilerOptions options = new CompilerOptions();
        options.setJ2clMinifierEnabled(true);
        options.setJ2clPass(CompilerOptions.J2clPassMode.AUTO);
        options.setEnvironment(CompilerOptions.Environment.valueOf(env));
        options.setClosurePass(true);
        options.setLanguageIn(CompilerOptions.LanguageMode.ECMASCRIPT_NEXT);
        options.setLanguageOut(CompilerOptions.LanguageMode.fromString(languageOut));
        options.addWarningsGuard(new ClosureCompilerWarningsGuard());

        options.setRemoveJ2clAsserts(!checkAssertions);

        if (checkAssertions) {
            options.setDefineReplacements(new TreeMap<>(defines));
        } else {
            TreeMap<String, Object> testDefines = new TreeMap<>(defines);
            testDefines.put("jre.checks.checkLevel", "MINIMAL");
            options.setDefineReplacements(testDefines);
        }

        CompilationLevel level = CompilationLevel.fromString(compilationLevel);
        if (level != null) {
            level.setOptionsForCompilationLevel(options);
            XtbResolver.applyDefaultMessageBundle(options, level);
        } else {
            CompilationLevel.BUNDLE.setOptionsForCompilationLevel(options);
        }
        // The J2CL JUnit runtime discovers adapter methods by their JavaScript names
        // (test*, setUp, tearDown, ...). Preserve/export those names under ADVANCED,
        // matching Closure's --export_test_functions behavior used by the old plugin.
        options.setExportTestFunctions(true);
        options.setSkipNonTranspilationPasses(false);
        options.setClosurePass(true);
        options.setDependencyOptions(DependencyOptions.sortOnly());

        XtbResolver.applyTranslations(options, translationsFile, defines, project.getBasedir(), java.util.Collections.emptyList(), new MavenBuildLog(this));

        return options;
    }

    private CompilerOptions createWasmTestClosureOptions(String scriptFilename) {
        CompilerOptions options = new CompilerOptions();
        options.setClosurePass(true);
        options.setEnvironment(CompilerOptions.Environment.valueOf(env));
        options.setLanguageIn(CompilerOptions.LanguageMode.ECMASCRIPT_NEXT);
        options.setLanguageOut(CompilerOptions.LanguageMode.ECMASCRIPT5);
        options.addWarningsGuard(new ClosureCompilerWarningsGuard());
        options.setDependencyOptions(DependencyOptions.sortOnly());
        CompilationLevel.SIMPLE_OPTIMIZATIONS.setOptionsForCompilationLevel(options);
        return options;
    }

    /** Replaces the template's single test script tag with one tag per script, in load order. */
    static String renderTestHtml(String template, List<String> scriptFileNames) {
        String scriptTag = "<script src='<TEST_SCRIPT>' type='text/javascript'></script>";
        if (!template.contains(scriptTag)) {
            throw new IllegalStateException("junit.html must contain " + scriptTag);
        }
        StringBuilder tags = new StringBuilder();
        for (String name : scriptFileNames) {
            if (tags.length() > 0) {
                tags.append('\n');
            }
            tags.append(scriptTag.replace("<TEST_SCRIPT>", name));
        }
        return template.replace(scriptTag, tags.toString());
    }

    private void generateTestHtml(Path outputJsPath, String testScriptFilename) throws IOException {
        generateTestHtml(outputJsPath, List.of(Paths.get(testScriptFilename).getFileName().toString()));
    }

    private void generateTestHtml(Path outputJsPath, List<String> scriptFileNames) throws IOException {
        try (InputStream is = TestJ2clPluginMojo.class.getResourceAsStream("/junit.html");
             InputStreamReader reader = new InputStreamReader(is, StandardCharsets.UTF_8)) {
            String html = renderTestHtml(CharStreams.toString(reader), scriptFileNames);

            Path htmlPath = outputJsPath.resolveSibling(
                    outputJsPath.getFileName().toString().replace(".js", ".html"));
            Files.writeString(htmlPath, html, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        }
    }


    private List<Dependency> flattenDependencies(Dependency root) {
        Set<Dependency> processed = new HashSet<>();
        List<Dependency> result = new ArrayList<>();
        Queue<Dependency> queue = new LinkedList<>(root.getDependencies());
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

    private WebDriver createBrowser() throws MojoExecutionException {
        if ("chrome".equalsIgnoreCase(webdriver)) {
            ChromeOptions chromeOptions = new ChromeOptions();
            chromeOptions.addArguments("--headless=new", "--window-size=1920,1200", "--no-sandbox", "--disable-dev-shm-usage");
            LoggingPreferences loggingPreferences = new LoggingPreferences();
            loggingPreferences.enable(LogType.BROWSER, Level.ALL);
            chromeOptions.setCapability("goog:loggingPrefs", loggingPreferences);
            return new ChromeDriver(chromeOptions);
        } else if ("htmlunit".equalsIgnoreCase(webdriver)) {
            HtmlUnitDriver driver = new HtmlUnitDriver(BrowserVersion.BEST_SUPPORTED, true);
            driver.getWebClient().getOptions().setFetchPolyfillEnabled(true);
            return driver;
        }
        throw new MojoExecutionException("Unsupported webdriver type: " + webdriver);
    }

    private void analyzeLog(WebDriver driver, BuildLog log) {
        if (driver == null) return;
        try {
            driver.manage().logs().get(LogType.BROWSER).getAll().forEach(l -> {
                if (Level.SEVERE.equals(l.getLevel())) {
                    log.error(cleanForMavenLog(l.getMessage()));
                } else {
                    log.info(cleanForMavenLog(l.getMessage()));
                }
            });
        } catch (RuntimeException ignored) {
        }
    }

    private void resetBrowser(WebDriver driver) {
        try {
            driver.manage().logs().get(LogType.BROWSER).getAll();
        } catch (RuntimeException ignored) {
        }
        try {
            driver.manage().deleteAllCookies();
        } catch (RuntimeException ignored) {
        }
        driver.get("about:blank");
    }

    private static boolean isSuccess(WebDriver d) {
        return (Boolean) ((JavascriptExecutor) d).executeScript("return window.G_testRunner.isSuccess()");
    }

    /**
     * Returns how many test methods the finished page ran, as a suffix for the result line: a test class that
     * passes says nothing about the number of methods that were executed in the browser.
     */
    static String testCounts(WebDriver d) {
        Object counts;
        try {
            counts = ((JavascriptExecutor) d).executeScript(
                    "try { var r = window.G_testRunner.testCase.getResult();"
                            + " return [r.runCount, r.totalCount, r.successCount]; } catch (e) { return null; }");
        } catch (RuntimeException e) {
            return "";
        }
        // The names are gone when the test was compiled with property renaming.
        if (!(counts instanceof List<?> values) || values.size() != 3
                || !values.stream().allMatch(Number.class::isInstance)) {
            return "";
        }
        long run = ((Number) values.get(0)).longValue();
        long total = ((Number) values.get(1)).longValue();
        long passed = ((Number) values.get(2)).longValue();
        return " (" + run + " of " + total + " test methods run, " + passed + " passed)";
    }

    private static boolean isFinished(WebDriver d) {
        return (Boolean) ((JavascriptExecutor) d).executeScript(
                "return !!(window.G_testRunner && window.G_testRunner.isFinished())");
    }

    private String cleanForMavenLog(String input) {
        if (input == null) return "";
        String text = input.contains("\"") ? input.substring(input.indexOf("\"")) : input;
        text = text.replace("\"", "");
        text = text.replace("\\n", "%n");
        text = text.replace("\\u003C", "<");
        return text;
    }

    private String getJ2clVersion() {
        String coords = jreJar;
        return coords.substring(coords.lastIndexOf(':') + 1);
    }
}
