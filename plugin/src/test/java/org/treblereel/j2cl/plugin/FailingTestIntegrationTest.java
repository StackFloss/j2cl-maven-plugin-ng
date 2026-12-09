package org.treblereel.j2cl.plugin;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Builds {@code tests/failing-htmlunit-test}, whose only test throws, with the installed plugin. That build is not
 * a module of the tests reactor, because it has to fail.
 */
@EnabledIfSystemProperty(named = "j2cl.integration", matches = "true")
class FailingTestIntegrationTest {

    @Test
    void failingJ2clTestFailsTheBuild() throws Exception {
        Path project = Path.of(System.getProperty("basedir")).getParent().resolve("tests/failing-htmlunit-test");

        try (MavenProcess maven = new MavenProcess(project, "package", "-Dcheckstyle.skip")) {
            int exit = maven.awaitExit(Duration.ofMinutes(10));
            List<String> output = maven.since(0);
            String log = String.join("\n", output);

            assertNotEquals(0, exit, log);
            // The test was compiled by J2CL and ran in the browser: it is not a compilation or a JVM failure.
            assertTrue(contains(output, "Test started: j2clsample.tests.MyTypeTest"), log);
            assertTrue(contains(output, "Test failed: j2clsample.tests.MyTypeTest (1 of 1 test methods run, 0 passed)"),
                    log);
            assertTrue(output.stream().anyMatch(line -> line.contains("Failed to execute goal")
                    && line.contains("j2cl-maven-plugin") && line.contains(":test")
                    && line.contains("At least one test failed")), log);
        }
    }

    private static boolean contains(List<String> lines, String text) {
        return lines.stream().anyMatch(line -> line.contains(text));
    }
}
