package org.treblereel.j2cl.plugin;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestHtmlRenderingTest {

    @Test
    void singleScriptKeepsTheTemplateShape() throws IOException {
        String html = TestJ2clPluginMojo.renderTestHtml(template(), List.of("test-foo.MyTest.js"));
        assertTrue(html.contains("<script src='test-foo.MyTest.js' type='text/javascript'></script>"));
        assertFalse(html.contains("<TEST_SCRIPT>"));
    }

    @Test
    void chunkedPageLoadsTheSharedChunkBeforeTheTestChunk() throws IOException {
        String html = TestJ2clPluginMojo.renderTestHtml(template(),
                List.of("test-common.js", "test-foo.MyTest.js"));
        int common = html.indexOf("<script src='test-common.js'");
        int test = html.indexOf("<script src='test-foo.MyTest.js'");
        assertTrue(common >= 0, html);
        assertTrue(test > common, html);
        assertEquals(2, html.split("<script ", -1).length - 1, html);
        assertFalse(html.contains("<TEST_SCRIPT>"));
    }

    @Test
    void templateWithoutScriptTagIsRejected() {
        assertThrows(IllegalStateException.class,
                () -> TestJ2clPluginMojo.renderTestHtml("<html></html>", List.of("a.js")));
    }

    private static String template() throws IOException {
        try (InputStream in = TestJ2clPluginMojo.class.getResourceAsStream("/junit.html")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
