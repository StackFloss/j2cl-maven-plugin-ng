package org.treblereel.j2cl.plugin;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebDriverException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class TestReportingTest {

    @Test
    void reportsHowManyTestMethodsRan() {
        assertEquals(" (3 of 4 test methods run, 2 passed)",
                TestJ2clPluginMojo.testCounts(browserReturning(() -> List.of(3L, 4L, 2L))));
    }

    @Test
    void reportsNothingWhenTheRunnerDoesNotExposeTheCounts() {
        assertEquals("", TestJ2clPluginMojo.testCounts(browserReturning(() -> null)));
        // Property renaming removes the names: the fields read as undefined.
        assertEquals("", TestJ2clPluginMojo.testCounts(browserReturning(() -> java.util.Arrays.asList(null, null, null))));
        assertEquals("", TestJ2clPluginMojo.testCounts(browserReturning(() -> {
            throw new WebDriverException("script failed");
        })));
    }

    @Test
    void publishesWhatFollowsThePublicDirectory() {
        assertEquals(Path.of("publicfile.js"),
                TestJ2clPluginMojo.publicResourcePath(Path.of("com/example/public/publicfile.js")));
        assertEquals(Path.of("css/site.css"),
                TestJ2clPluginMojo.publicResourcePath(Path.of("com/example/public/css/site.css")));
        assertEquals(Path.of("metainf.txt"),
                TestJ2clPluginMojo.publicResourcePath(Path.of("META-INF/resources/metainf.txt")));
    }

    @Test
    void doesNotPublishOtherFiles() {
        assertNull(TestJ2clPluginMojo.publicResourcePath(Path.of("com/example/App.java")));
        assertNull(TestJ2clPluginMojo.publicResourcePath(Path.of("META-INF/MANIFEST.MF")));
        assertNull(TestJ2clPluginMojo.publicResourcePath(Path.of("META-INF/resources")));
        // A file that is merely called "public" is not a directory of static resources.
        assertNull(TestJ2clPluginMojo.publicResourcePath(Path.of("com/example/public")));
    }

    private static WebDriver browserReturning(Supplier<Object> scriptResult) {
        return (WebDriver) Proxy.newProxyInstance(TestReportingTest.class.getClassLoader(),
                new Class<?>[] {WebDriver.class, JavascriptExecutor.class}, (proxy, method, args) -> {
                    if (method.getName().equals("executeScript")) {
                        return scriptResult.get();
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }
}
