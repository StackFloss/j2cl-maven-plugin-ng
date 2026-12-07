[![GitHub license](https://img.shields.io/github/license/treblereel/j2cl-maven-plugin-ng)](https://github.com/treblereel/j2cl-maven-plugin-ng/blob/main/LICENSE)
[![Maven Central](https://img.shields.io/maven-central/v/org.treblereel.j2cl.plugin/j2cl-maven-plugin)](https://central.sonatype.com/artifact/org.treblereel.j2cl.plugin/j2cl-maven-plugin)
![Gitter](https://img.shields.io/gitter/room/vertispan/j2cl)
[![Java CI with Maven](https://github.com/treblereel/j2cl-maven-plugin-ng/actions/workflows/maven.yml/badge.svg)](https://github.com/treblereel/j2cl-maven-plugin-ng/actions/workflows/maven.yml)

# j2cl-maven-plugin

A Maven plugin for transpiling Java code to JavaScript or WebAssembly (WASM) using [J2CL](https://github.com/nicka-kie/nicka-nicka-nicka) (Java to Closure Compiler) and optimizing it with [Google Closure Compiler](https://developers.google.com/closure/compiler) or [Binaryen](https://github.com/WebAssembly/binaryen).

## Coordinates

```xml
<groupId>org.treblereel.j2cl.plugin</groupId>
<artifactId>j2cl-maven-plugin</artifactId>
<version>0.24</version>
```

## Requirements

- Java 21+
- Maven 3.9.11+

---

## Key Terms

| Term | Description |
|------|-------------|
| **J2CL** | Java to Closure Compiler — a transpiler that converts Java code into JavaScript compatible with Google Closure Compiler |
| **Closure Compiler** | Google's JavaScript compiler that performs optimization, minification, and dead-code elimination |
| **Transpilation** | The process of converting Java sources into JavaScript code via J2CL |
| **Stripped sources** | Java sources with `@GwtIncompatible`-annotated members removed |
| **Bytecode** | Java `.class` files compiled via Turbine (a fast header compiler) |
| **Transpiled JS** | JavaScript code produced by J2CL transpilation |
| **Optimized JS** | JavaScript that has been optimized by Closure Compiler |
| **Bundled JS** | JavaScript bundled separately per dependency |
| **Native JS** | Hand-written JavaScript files (`.native.js`) that complement Java classes |
| **JsInterop** | Annotations (`@JsType`, `@JsMethod`, `@JsProperty`) for Java-JavaScript interoperability |
| **Super-source** | A GWT mechanism for substituting Java classes with platform-specific implementations |
| **Defines** | Closure Compiler compile-time constants (`@define`), set at build time |
| **Externs** | Type declarations for external JS libraries used by Closure Compiler |
| **XTB** | XML Translation Bundle — a translation file format for internationalization |
| **Reactor dependency** | A module from the current Maven reactor (multi-module build) |
| **JAR dependency** | An external dependency from a Maven repository |
| **WASM** | WebAssembly — a binary instruction format; the plugin can compile Java to WASM instead of JavaScript |
| **WAT** | WebAssembly Text format — human-readable form of WASM, produced by the J2CL transpiler |
| **Binaryen / wasm-opt** | WebAssembly optimizer that converts WAT to optimized `.wasm` binary |
| **WASM Entry Point** | A `public static` Java method exported from the WASM module, callable from JavaScript |
| **wasm:js-string** | A WebAssembly builtin module for string operations, provided by the browser engine |
| **--closed-world** | A wasm-opt flag that restricts types at the module boundary to primitives |

---

## Goals

### `compile`

Transpiles Java code to JavaScript and runs Closure Compiler optimization.

- **Phase**: `compile`
- **Dependency resolution**: `COMPILE_PLUS_RUNTIME`

```xml
<execution>
    <id>compile</id>
    <goals>
        <goal>compile</goal>
    </goals>
</execution>
```

### `test`

Transpiles test Java sources to JavaScript and runs them in a headless browser.

- **Phase**: `test`
- **Dependency resolution**: `TEST`
- Discovers tests via `@J2clTestInput`
- Compiles each test separately with Closure Compiler
- Generates an HTML harness and runs it in HtmlUnit or Chrome

```xml
<execution>
    <id>test</id>
    <goals>
        <goal>test</goal>
    </goals>
</execution>
```

### `watch`

Watch mode — monitors source files for changes and automatically rebuilds the project.

- **Phase**: not bound to any phase (invoked manually)
- **Dependency resolution**: `COMPILE_PLUS_RUNTIME` (collection only)
- Watches all source directories, including reactor modules
- Uses native file events on macOS (FSEvents, through [directory-watcher](https://github.com/gmethvin/directory-watcher)),
  where the JDK watch service polls; if they are unavailable it falls back to polling with a warning
- Builds once no file has changed for 200ms, so a checkout or "save all" ends up in one rebuild
- Edits made during the initial compilation are rebuilt right after it
- Uses `SIMPLE_OPTIMIZATIONS` and enables sourcemaps by default

```bash
mvn j2cl:watch
```

In a multi-module build, run it from the root. It runs once (it is an aggregator) and watches every
application in the reactor: each non-`pom` module that declares the plugin in its `<build><plugins>`
(modules where the plugin is only in `<pluginManagement>` are libraries). Each application uses its own
plugin configuration, and a change in a shared module rebuilds every application that depends on it.
Use `-pl` to restrict the reactor:

```bash
mvn j2cl:watch -P showcase
mvn j2cl:watch -pl app
```

Nothing has to be installed or compiled first: reactor modules are compiled from their sources, and only
external dependencies are resolved from repositories. The exception is a reactor module used as a `provided`
dependency, such as an annotation processor, which runs from its build output (`target/classes` or its jar),
so compile it once before starting watch.

Watch picks up edits to files and new Java packages in the source and resource directories that exist when it
starts. Restart it after adding a source or resource directory, a module, or after changing a `pom.xml`.
A watched directory that is deleted is no longer watched, even when it is created again: watch warns about it,
and fails once no watched directory is left.

---

## Build Pipeline

The plugin processes each dependency (including the project itself) through a chain of tasks:

```
Sources
  └─> UnzipTask         — extract JAR/ZIP dependencies
  └─> ByteCodeTask      — compile Java → bytecode (via Turbine)
  └─> StripSourcesTask  — remove @GwtIncompatible members
  └─> J2CLTask          — transpile Java → JavaScript (J2CL)
  └─> ClosureTask       — optimize with Closure Compiler
  └─> FinalTask         — copy output to the webapp directory
```

When `compilationLevel=BUNDLE_JAR`, `ClosureTask` → `FinalTask` is replaced with:

```
  └─> ClosureBundleTask — bundle JS per dependency
  └─> BundleJarTask     — generate a loader for all bundles
```

When `backend=WASM`, the pipeline switches to:

```
Sources
  └─> UnzipTask           — extract JAR/ZIP dependencies
  └─> ByteCodeTask        — compile Java → bytecode (via Turbine)
  └─> StripSourcesTask    — remove @GwtIncompatible members
  └─> J2CLTask (WASM)     — transpile Java → WAT (WebAssembly Text)
  └─> WasmBundlerTask     — merge WAT modules, generate exports/imports
  └─> BinaryenTask        — optimize WAT → .wasm binary (via wasm-opt)
  └─> WasmFinalTask       — assemble output (.wasm, imports.js, public/ resources)
```

Tasks run in parallel on virtual threads (Java 21+). Each dependency's `.success` marker records completed stages and their configuration fingerprints. Cached stages are reused only when their inputs and relevant settings match. Changes to reactor sources invalidate dependent modules; changes to Closure settings rebuild the JavaScript output while retaining compatible Java transpilation results. Markers from older plugin versions without configuration fingerprints are rebuilt automatically on first use.

---

## Configuration Parameters

### Core Parameters

| Parameter | Default | Description |
|-----------|---------|-------------|
| `compilationLevel` | `ADVANCED_OPTIMIZATIONS` | Closure Compiler optimization level |
| `initialScriptFilename` | `${project.artifactId}/${project.artifactId}.js` | Output JS filename |
| `webappDirectory` | `${project.build.directory}/${project.build.finalName}` | Output directory for build artifacts |
| `enableSourcemaps` | `false` | Generate source maps |
| `languageOut` | `ECMASCRIPT_2017` | Target ECMAScript version |
| `checkAssertions` | `false` | Keep `assert` statements in the output JS |
| `env` | `BROWSER` | Closure Compiler environment (`BROWSER` / `NODEJS`) |
| `rewritePolyfills` | `false` | Rewrite ES6 library calls to use polyfills |
| `defines` | _(empty)_ | Compile-time `@define` variables (key-value pairs) |
| `translationsFile` | _(none)_ | XTB translation file for internationalization |
| `annotationProcessorsArgs` | _(empty)_ | Arguments for annotation processors (key-value pairs) |

### Compilation Levels (`compilationLevel`)

| Level | Description |
|-------|-------------|
| `ADVANCED_OPTIMIZATIONS` | Aggressive optimization: renaming, dead-code elimination. For production |
| `SIMPLE_OPTIMIZATIONS` | Optimizations that don't change the public API |
| `WHITESPACE_ONLY` | Only removes whitespace and comments |
| `BUNDLE` | Concatenates files, prepends defines, provides sourcemaps |
| `BUNDLE_JAR` | Caches bundles per dependency. Enables incremental builds |

### `test` Parameters

| Parameter | Default | Property | Description |
|-----------|---------|----------|-------------|
| `compilationLevel` | `SIMPLE_OPTIMIZATIONS` | `compilationLevel` | Optimization level for tests |
| `languageOut` | `ECMASCRIPT5` | `languageOut` | Target ECMAScript version |
| `webdriver` | `htmlunit` | — | Browser driver: `htmlunit` or `chrome` |
| `checkAssertions` | `true` | — | Enable assertion checks |
| `testTimeout` | `60` | `j2cl.test.timeout` | Test timeout in seconds |
| `testChunks` | `true` | `j2cl.test.chunks` | Compile all tests in one Closure run (see below); `false` compiles each test class separately |
| `skipTests` | `false` | `skipTests` | Skip test execution (compilation still runs) |
| `skip` | `false` | `maven.test.skip` | Skip the test goal entirely |

#### Test compilation

By default the `test` goal compiles every discovered test class in **one** Closure Compiler run
split into chunks: `test-common.js` holds all shared code (JRE, dependencies, test classes) and each
`test-<TestClass>.js` only starts that class's test suite. Each test still runs on its own page,
which loads both scripts. Parsing and optimization happen once instead of once per test class, which
matters most with `ADVANCED_OPTIMIZATIONS`: a suite of 82 test classes went from about 41 minutes
to under a minute of Closure compilation.

Set `testChunks` to `false` (or pass `-Dj2cl.test.chunks=false`) to compile each test class in its
own Closure run, as earlier versions did.

### `watch` Parameters

| Parameter | Default | Property | Description |
|-----------|---------|----------|-------------|
| `watchCompilationLevel` | `SIMPLE_OPTIMIZATIONS` | `j2cl.watch.compilationLevel` | Optimization level in watch mode |
| `watchEnableSourcemaps` | `true` | `j2cl.watch.enableSourcemaps` | Enable sourcemaps in watch mode |

### Shared Cache Parameters (all goals)

| Parameter | Default | Property | Description |
|-----------|---------|----------|-------------|
| `sharedCacheDir` | _(none)_ | `j2cl.sharedCacheDir` | Folder shared with other builds for the stages of jar dependencies. Unset, everything stays in the project's build directory |
| `sharedCacheVerify` | `false` | `j2cl.sharedCacheVerify` | Check every shared file's SHA-256 on use, not only its name and size |
| `sharedCacheMaxAgeDays` | `30` | `j2cl.sharedCacheMaxAgeDays` | Delete shared entries unused for this many days |

Every project transpiles the same libraries (the JRE, elemental2, …) in its own `target`, so a new checkout, a second
clone or a Git worktree builds them all again. With `sharedCacheDir` set, the stages of a jar dependency whose own
dependencies are all jars are built once per machine and reused by every build that points at the same folder,
including builds running at the same time:

```bash
mvn j2cl:build -Dj2cl.sharedCacheDir=$HOME/.m2/j2cl-shared-cache
```

- **Keys.** An entry is named by a hash of everything its stage reads: the stage, the jar's contents, the build
  configuration for the stage, the plugin version and the contents of the jars it compiles against. Different settings
  (say, `ADVANCED_OPTIMIZATIONS` and `BUNDLE_JAR`) get different entries side by side.
- **No locks.** An entry is built in a temporary folder and moved into place atomically, so an entry that exists is
  complete and is never rewritten. Two builds that need the same missing entry both build it; the first to finish
  publishes it.
- **Damage.** Each entry has an `entry.json` with its key's inputs, who built it and when, and every file's size and
  SHA-256. Each use checks the files' names and sizes (`sharedCacheVerify` also checks their contents); an entry that
  doesn't match is moved aside (`.bad-*`), with a warning, and rebuilt. To rebuild everything, delete the folder
  while no build is running.
- **What stays local.** The project's own modules, jars that depend on a module of the reactor, and the stages that
  publish into `webappDirectory`.
- **Size.** Entries unused for `sharedCacheMaxAgeDays` and leftovers of interrupted builds are deleted, at most once a
  day.

---

## Examples

### Minimal Configuration

```xml
<build>
    <plugins>
        <plugin>
            <groupId>org.treblereel.j2cl.plugin</groupId>
            <artifactId>j2cl-maven-plugin</artifactId>
            <version>0.24</version>
            <executions>
                <execution>
                    <id>compile</id>
                    <goals>
                        <goal>compile</goal>
                    </goals>
                </execution>
            </executions>
        </plugin>
    </plugins>
</build>
```

### Production Build with Defines

```xml
<plugin>
    <groupId>org.treblereel.j2cl.plugin</groupId>
    <artifactId>j2cl-maven-plugin</artifactId>
    <version>0.24</version>
    <executions>
        <execution>
            <id>compile</id>
            <goals>
                <goal>compile</goal>
            </goals>
            <configuration>
                <compilationLevel>ADVANCED_OPTIMIZATIONS</compilationLevel>
                <initialScriptFilename>myapp/app.js</initialScriptFilename>
                <webappDirectory>${project.build.directory}/dist</webappDirectory>
                <languageOut>ECMASCRIPT_2020</languageOut>
                <defines>
                    <app.version>${project.version}</app.version>
                    <app.debug>false</app.debug>
                </defines>
            </configuration>
        </execution>
    </executions>
</plugin>
```

### Compilation + Tests

```xml
<dependencies>
    <dependency>
        <groupId>com.google.jsinterop</groupId>
        <artifactId>jsinterop-annotations</artifactId>
        <version>2.1.0</version>
    </dependency>
    <dependency>
        <groupId>org.treblereel.j2cl</groupId>
        <artifactId>junit-annotations</artifactId>
        <version>v20260906-1</version>
        <scope>test</scope>
    </dependency>
    <dependency>
        <groupId>org.treblereel.j2cl</groupId>
        <artifactId>junit-emul</artifactId>
        <version>v20260906-1</version>
        <scope>test</scope>
    </dependency>
    <dependency>
        <groupId>org.treblereel.j2cl</groupId>
        <artifactId>gwttestcase-emul</artifactId>
        <version>v20260906-1</version>
        <scope>test</scope>
    </dependency>
</dependencies>

<build>
    <plugins>
        <plugin>
            <groupId>org.treblereel.j2cl.plugin</groupId>
            <artifactId>j2cl-maven-plugin</artifactId>
            <version>0.24</version>
            <executions>
                <execution>
                    <id>compile</id>
                    <goals>
                        <goal>compile</goal>
                    </goals>
                </execution>
                <execution>
                    <id>test</id>
                    <goals>
                        <goal>test</goal>
                    </goals>
                </execution>
            </executions>
        </plugin>
    </plugins>
</build>
```

### Internationalization (XTB)

```xml
<execution>
    <id>compile</id>
    <goals>
        <goal>compile</goal>
    </goals>
    <configuration>
        <translationsFile>
            <file>${project.basedir}/translations_fr.xtb</file>
        </translationsFile>
        <defines>
            <goog.LOCALE>fr</goog.LOCALE>
        </defines>
    </configuration>
</execution>
```

Auto-detect XTB file by locale:

```xml
<translationsFile>
    <auto>true</auto>
</translationsFile>
<defines>
    <goog.LOCALE>de</goog.LOCALE>
</defines>
```

### Annotation Processors with Arguments

All `defines` are also passed to annotation processors as `-Akey=value` options,
available through `processingEnv.getOptions()`. Keys are preserved and values are
converted to strings, including booleans and numbers. Explicit
`annotationProcessorsArgs` override matching defines for APT only.

```xml
<configuration>
    <defines>
        <goog.LOCALE>fr</goog.LOCALE>
    </defines>
    <annotationProcessorsArgs>
        <optionName>my-option</optionName>
    </annotationProcessorsArgs>
</configuration>
```

Here the processor receives `goog.LOCALE=fr` and `optionName=my-option`.
Changing the effective APT options invalidates generated sources and downstream
compilation caches in build, test and watch mode.

This applies to processors executed by the J2CL plugin. In `IGNORE_MAVEN` mode,
Maven's own processors take their options from `maven-compiler-plugin`.

### Resources Available to Annotation Processors

The plugin prepares APT resource inputs from each reactor project's effective Maven model,
including resource includes/excludes, filtering, filter files, encoding and `targetPath`.
It uses the Maven filtering library and a separate cache directory, so resource preparation
also works before the normal `process-resources` phase without reading stale `target/classes`.
Custom resource generators must run and register their output roots before J2CL processing.

For test APT, the current project's test resources enrich its main resources. Test files
win when both define the same output path. These project resources precede dependency
resources. Reactor dependencies contribute their own main resources; their test resources
are included only through an explicitly selected test artifact such as a `test-jar`.
External dependencies contribute their original packaged resources without applying the
consumer's filtering configuration again.

Prepared directories and original dependency artifacts are exposed through the processor
loader and `Filer.getResource(ANNOTATION_PROCESSOR_PATH, ...)`. Resource-only directories
are kept out of Turbine's compilation classpath. Turbine 0.14.0 does not support Filer's
`SOURCE_PATH`; processors must tolerate unsupported locations and read `FileObject`
streams/readers rather than require physical files. Resources generated by another
processor in the same invocation must be read through supported output locations once
available in the processing rounds.

Resource contents, selection/filtering settings, properties, filter files and dependency
artifact contents participate in cache invalidation. Watch monitors resource roots,
filter files and dependency artifacts, including root deletion/recreation. Restart watch
after a POM change to reload the effective Maven model; the plugin reports this requirement.

### JsInterop — Java Class Example

```java
package example;

import jsinterop.annotations.JsType;

@JsType
public class HelloWorld {

    public static String getHelloWorld() {
        return "Hello from Java!";
    }
}
```

After the build, the method is accessible from JavaScript:

```javascript
console.log(example.HelloWorld.getHelloWorld()); // "Hello from Java!"
```

---

## WASM Backend

The plugin supports compiling Java to **WebAssembly** (WASM) as an alternative to the default Closure Compiler JavaScript backend. Set `<backend>WASM</backend>` and declare entry points to export.

### Build Pipeline (WASM)

```
Sources
  └─> UnzipTask           — extract JAR/ZIP dependencies
  └─> ByteCodeTask        — compile Java → bytecode (via Turbine)
  └─> StripSourcesTask    — remove @GwtIncompatible members
  └─> J2CLTask (WASM)     — transpile Java → WAT (WebAssembly Text)
  └─> WasmBundlerTask     — merge WAT modules, generate exports and imports
  └─> BinaryenTask        — optimize WAT → .wasm binary (via wasm-opt)
  └─> WasmFinalTask       — copy .wasm, imports.js, module.js to webapp directory
                             and copy public/ resources to the output root
```

### WASM Configuration

| Parameter | Default | Description |
|-----------|---------|-------------|
| `backend` | `CLOSURE` | Set to `WASM` for WebAssembly output |
| `compilationLevel` | `ADVANCED_OPTIMIZATIONS` | Use `BUNDLE` for WASM |
| `wasmEntryPoints` | _(empty)_ | List of `qualified.ClassName#methodName` patterns to export |

### Entry Points

Entry points define which Java methods become WASM exports, callable from JavaScript. Each entry point follows the format `package.ClassName#methodName`:

```xml
<wasmEntryPoints>
    <wasmEntryPoint>example.wasm.Calculator#add</wasmEntryPoint>
    <wasmEntryPoint>example.wasm.Calculator#multiply</wasmEntryPoint>
</wasmEntryPoints>
```

**Constraints:**
- Exported methods must be `public static`
- Parameter and return types must be **primitives** (`int`, `long`, `boolean`, `double`) — `String` and object types cannot cross the WASM export boundary due to `--closed-world` optimization
- Wildcard `.*` is supported: `example.wasm.Calculator#*` exports all public static methods

### Minimal WASM Example

**pom.xml:**

```xml
<build>
    <plugins>
        <plugin>
            <groupId>org.treblereel.j2cl.plugin</groupId>
            <artifactId>j2cl-maven-plugin</artifactId>
            <version>0.24</version>
            <executions>
                <execution>
                    <id>compile</id>
                    <goals><goal>compile</goal></goals>
                </execution>
            </executions>
            <configuration>
                <backend>WASM</backend>
                <compilationLevel>BUNDLE</compilationLevel>
                <wasmEntryPoints>
                    <wasmEntryPoint>example.wasm.Calculator#add</wasmEntryPoint>
                    <wasmEntryPoint>example.wasm.Calculator#multiply</wasmEntryPoint>
                </wasmEntryPoints>
            </configuration>
        </plugin>
    </plugins>
</build>
```

**Java code:**

```java
package example.wasm;

public class Calculator {
    public static int add(int a, int b) {
        return a + b;
    }
    public static int multiply(int a, int b) {
        return a * b;
    }
}
```

### Output Structure

After `mvn compile`, the output goes to `target/${project.build.finalName}/`:

```
target/my-project-1.0/
├── index.html                         ← from src/main/java/.../public/
└── my-project/
    ├── my-project.wasm                ← compiled WASM binary
    ├── my-project.wasm.map            ← source maps
    ├── my-project.imports.js          ← standalone ES module with import bindings
    ├── my-project.module.js           ← ES module loader
    └── my-project.symbols             ← debug symbols
```

Static resources (HTML, CSS, images) should be placed in a `public/` directory inside your Java source tree (e.g. `src/main/java/example/wasm/public/index.html`). The plugin copies `public/` contents to the output root.

### Loading WASM from HTML

The generated loader includes the JRE import bindings and resolves the WASM URL relative to itself:

```html
<script type="module">
import { instantiate } from './my-project/my-project.module.js';

const instance = await instantiate();
console.log(instance.exports.add(2, 3));       // 5
console.log(instance.exports.multiply(4, 7));  // 28
</script>
```

The loader passes `builtins` and `importedStringConstants` as compile options to
`WebAssembly.instantiateStreaming`. Serve the output over HTTP with the `.wasm`
file's content type set to `application/wasm`.

### WASM → JS Callbacks

Use `@JsMethod(namespace = JsPackage.GLOBAL)` to declare JavaScript functions that WASM can call. These become WASM imports that you provide in the import object:

```java
import jsinterop.annotations.JsMethod;
import jsinterop.annotations.JsPackage;

public class Bridge {

    // Declare JS functions callable from WASM
    @JsMethod(namespace = JsPackage.GLOBAL, name = "onResult")
    private static native void onResult(int value);

    // Exported entry point that calls back into JS
    public static int computeAndNotify(int a, int b) {
        int result = a + b;
        onResult(result);  // calls JS function
        return result;
    }
}
```

Provide the callback in the import object:

```js
'imports': {
    'onResult': (value) => document.getElementById('result').textContent = value,
    // ... other imports
}
```

Callback parameters must be **primitives** — `String` and object types cannot cross the WASM→JS boundary in exported/imported functions.

### WASM DOM Access

WASM code can access browser DOM APIs directly via `@JsType(isNative = true)` bindings. This avoids writing JS glue — the WASM module calls DOM methods through its import table:

```java
import jsinterop.annotations.*;

@JsType(isNative = true, name = "Document", namespace = JsPackage.GLOBAL)
public class JsDocument {
    @JsMethod
    public native JsElement createElement(String tagName);

    @JsMethod
    public native JsElement getElementById(String id);
}

@JsType(isNative = true, name = "Element", namespace = JsPackage.GLOBAL)
public class JsElement {
    @JsProperty
    public native void setInnerText(String text);

    @JsMethod
    public native void appendChild(JsElement child);

    @JsProperty
    public native JsStyle getStyle();
}
```

Use from a WASM entry point:

```java
public class DomDemo {
    @JsProperty(namespace = JsPackage.GLOBAL, name = "document")
    private static native JsDocument getDocument();

    public static int createElements(int count) {
        JsDocument doc = getDocument();
        JsElement container = doc.getElementById("container");
        for (int i = 0; i < count; i++) {
            JsElement div = doc.createElement("div");
            div.setInnerText("Element #" + (i + 1));
            container.appendChild(div);
        }
        return count;
    }
}
```

The corresponding DOM imports must be provided:

```js
'imports': {
    'get document': () => document,
    'Document.createElement$1': (doc, tag) => doc.createElement(tag),
    'Document.getElementById$1': (doc, id) => doc.getElementById(id),
    'Element.appendChild$1': (el, child) => el.appendChild(child),
    'set Element.innerText': (el, text) => { el.innerText = text; },
    'get Element.style': (el) => el.style,
    // ...
}
```

**Note:** The import names follow j2cl conventions — instance methods get a `$N` suffix (arity), properties use `get`/`set` prefix. Check the generated `.imports.js` file for exact names.

### WASM Tests

WASM tests use the same `test` goal with `<backend>WASM</backend>`:

```xml
<configuration>
    <backend>WASM</backend>
    <compilationLevel>BUNDLE</compilationLevel>
</configuration>
<executions>
    <execution>
        <id>compile</id>
        <goals><goal>compile</goal></goals>
    </execution>
    <execution>
        <id>test</id>
        <goals><goal>test</goal></goals>
    </execution>
</executions>
```

Test classes use the standard `@J2clTestInput` annotation and JUnit 4 API, same as JavaScript backend tests.

### Browser Requirements

| Feature | Chrome | Firefox | Safari |
|---------|--------|---------|--------|
| WebAssembly GC | 119+ | 120+ | 18.2+ |
| JS String Builtins | 130+ | 128+ | 18.2+ |

The compiled WASM uses the GC proposal (struct/array types) and JS String Builtins (`wasm:js-string` module). Both are required.

---

## Dependency Replacement

The plugin automatically replaces certain dependencies for J2CL compatibility:

| Original | Replacement |
|----------|-------------|
| `com.google.jsinterop:base` | `org.kie.j2cl.tools.jsinterop:jsinterop-base:1.1.1` |
| `org.gwtproject:gwt-user` | _(excluded)_ |
| `org.gwtproject:gwt-dev` | _(excluded)_ |
| `org.gwtproject:gwt-servlet` | _(excluded)_ |
| `com.google.gwt:gwt-user` | _(excluded)_ |
| `com.google.gwt:gwt-dev` | _(excluded)_ |
| `com.google.gwt:gwt-servlet` | _(excluded)_ |
| `org.kie.j2cl.tools:jre` | _(excluded)_ |
| `org.kie.j2cl.tools:gwt-internal-annotations` | _(excluded)_ |

The last two are the J2CL runtime that `jsinterop-base` was built with; the plugin supplies its own
(`jreJar`, `internalAnnotationsJar`).

---

## Maven Commands

```bash
# Compile
mvn compile

# Compile + run tests
mvn test

# Watch mode (continuous rebuild)
mvn j2cl:watch
sad
# Skip tests
mvn compile -DskipTests

# Change optimization level
mvn compile -DcompilationLevel=BUNDLE

# Change target ECMAScript version
mvn compile -DlanguageOut=ECMASCRIPT_2020
```

---

## Building from Source

### Prerequisites

- JDK 21 or later
- Maven 3.9.11 or later

### Build the Plugin

```bash
git clone https://github.com/treblereel/j2cl-maven-plugin-ng.git
cd j2cl-maven-plugin-ng

# Build the plugin and install it to local Maven repository
mvn clean install -pl plugin

# Build everything including integration tests
mvn clean install
```

### Run Integration Tests Only

```bash
mvn clean verify -pl tests -am
```

---

## Contributing

Contributions are welcome! Here's how to get started:

1. **Fork** the repository on GitHub.
2. **Create a branch** for your feature or bug fix:
   ```bash
   git checkout -b feature/my-feature
   ```
3. **Make your changes** and make sure the build passes:
   ```bash
   mvn clean install
   ```
4. **Add integration tests** if your change affects plugin behavior — place them under `tests/`.
5. **Commit** your changes with a clear message describing what was changed and why.
6. **Push** your branch and open a **Pull Request** against `main`.

### Code Quality

The build enforces code quality automatically via Checkstyle (runs at `validate` phase):

- **No tab characters** — use spaces only.
- **No star imports** — all imports must be explicit.
- **No unused or redundant imports**.
- **Import ordering**: `java.*` → `jakarta/javax.*` → third-party → `static`, alphabetically sorted within each group, blank lines between groups.
- **Braces required** for `if`, `else`, `for`, `while`, `do`.
- **`equals()` and `hashCode()` must be overridden together**.

The Maven Enforcer plugin also validates:
- Maven 3.9.0+
- JDK 21+
- No duplicate dependency versions in POM

### Guidelines

- Follow existing code style — Checkstyle will enforce the basics.
- Keep PRs focused — one feature or fix per PR.
- Integration tests are preferred over unit tests for plugin behavior.
- Make sure all existing tests pass before submitting.

### Reporting Issues

If you find a bug or have a feature request, please [open an issue](https://github.com/treblereel/j2cl-maven-plugin-ng/issues) on GitHub with:

- Steps to reproduce (for bugs)
- Expected vs. actual behavior
- Plugin version and Java/Maven versions

---

## Releasing

Pushing a tag `r<version>` publishes that version of the plugin to Maven Central:

```bash
git tag r0.25.0
git push origin r0.25.0
```

The [release workflow](.github/workflows/release.yml) takes the version from the tag, so the POMs stay at
`9999-SNAPSHOT`. It runs the plugin's unit tests, signs the artifacts and publishes them without a manual step
in the Central Portal; a published version cannot be removed or replaced. The workflow needs these repository
secrets:

| Secret | Value |
|--------|-------|
| `CENTRAL_USERNAME`, `CENTRAL_PASSWORD` | A user token of the Central Portal |
| `GPG_PRIVATE_KEY` | The armored private key: `gpg --armor --export-secret-keys <key id>` |
| `GPG_PASSPHRASE` | The passphrase of that key |

To publish from a local machine instead, set the version and run:

```bash
mvn clean deploy -Prelease -pl plugin
```

The `release` profile activates:
- Source JAR attachment
- Javadoc JAR generation
- GPG artifact signing
- Publishing to Maven Central via Sonatype

---

## License

This project is licensed under the [Apache License 2.0](LICENSE).
