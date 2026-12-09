package org.treblereel.j2cl.plugin;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * A real Maven process, started in a project directory, whose output a test waits on.
 * <p>
 * A test never sleeps for a fixed time: it takes a {@link #mark()} before it changes a file and then waits for the
 * lines Maven prints after it.
 */
final class MavenProcess implements AutoCloseable {

    private final Process process;
    private final List<String> lines = new ArrayList<>();
    private final Thread reader;

    /** Starts {@code mvn -B} with the given goals and options. */
    MavenProcess(Path project, String... arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of(maven(), "-B"));
        command.addAll(List.of(arguments));
        ProcessBuilder builder = new ProcessBuilder(command).directory(project.toFile()).redirectErrorStream(true);
        // The JVM that runs the tests is the one the plugin was built for.
        builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
        process = builder.start();
        reader = Thread.ofPlatform().daemon().name("maven-output").start(this::read);
    }

    /** Starts the {@code watch} goal of the plugin under test, by its coordinates. */
    static MavenProcess watch(Path project, String... arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of(
                "org.treblereel.j2cl.plugin:j2cl-maven-plugin:" + Versions.PLUGIN_VERSION + ":watch"));
        command.addAll(List.of(arguments));
        return new MavenProcess(project, command.toArray(String[]::new));
    }

    private static String maven() {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        String executable = windows ? "mvn.cmd" : "mvn";
        // Surefire passes the home of the Maven that runs the tests; otherwise Maven comes from the PATH.
        String home = System.getProperty("maven.home", System.getenv("MAVEN_HOME"));
        if (home != null && Files.isRegularFile(Path.of(home, "bin", executable))) {
            return Path.of(home, "bin", executable).toString();
        }
        return executable;
    }

    private void read() {
        try (BufferedReader output = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = output.readLine()) != null) {
                synchronized (lines) {
                    lines.add(line);
                    lines.notifyAll();
                }
            }
        } catch (IOException e) {
            // The process was destroyed.
        }
        synchronized (lines) {
            lines.notifyAll();
        }
    }

    /** The position after the last line printed so far; lines printed from now on start here. */
    int mark() {
        synchronized (lines) {
            return lines.size();
        }
    }

    /** Waits for the first line containing the text and returns its position. */
    int await(String text, int from, Duration timeout) throws InterruptedException {
        return await(text, 1, from, timeout);
    }

    /** Waits until the text was printed the given number of times after the mark; returns the last position. */
    int await(String text, int occurrences, int from, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        int checked = from;
        int found = 0;
        synchronized (lines) {
            while (true) {
                for (; checked < lines.size(); checked++) {
                    if (lines.get(checked).contains(text) && ++found == occurrences) {
                        return checked;
                    }
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0 || !reader.isAlive()) {
                    return fail((reader.isAlive() ? "Timed out waiting for " : "Maven exited before printing ")
                            + occurrences + " x '" + text + "' (found " + found + "). Output since the mark:\n"
                            + String.join("\n", lines.subList(Math.min(from, lines.size()), lines.size())));
                }
                TimeUnit.NANOSECONDS.timedWait(lines, remaining);
            }
        }
    }

    /** The lines printed from the mark up to now. */
    List<String> since(int from) {
        synchronized (lines) {
            return List.copyOf(lines.subList(Math.min(from, lines.size()), lines.size()));
        }
    }

    /** Waits for Maven to exit and returns its exit code. */
    int awaitExit(Duration timeout) throws InterruptedException {
        if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
            return fail("Maven is still running. Output:\n" + String.join("\n", since(0)));
        }
        reader.join(TimeUnit.SECONDS.toMillis(10));
        return process.exitValue();
    }

    @Override
    public void close() throws InterruptedException {
        // On Windows mvn.cmd is a shell that started the JVM: stop the children as well.
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        process.waitFor(30, TimeUnit.SECONDS);
    }
}
