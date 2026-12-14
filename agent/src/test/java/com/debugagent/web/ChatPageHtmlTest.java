package com.debugagent.web;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatPageHtmlTest {

    @Test
    void pageReadsApiKeyFromQueryStringAndSendsItAsBearer() {
        String html = ChatPageHtml.render("/agent");
        assertTrue(html.contains("new URLSearchParams(location.search).get('api_key')"), "must read api_key from the URL");
        assertTrue(html.contains("h['Authorization'] = 'Bearer ' + AGENT_KEY"), "must send the key as a Bearer header");

        // Every /api/* fetch goes through authHeaders() - chat and clear alike.
        int chat = html.indexOf("fetch(BASE_PATH + '/api/chat'");
        int clear = html.indexOf("fetch(BASE_PATH + '/api/clear'");
        assertTrue(chat > 0 && clear > 0);
        assertTrue(html.substring(chat, chat + 200).contains("authHeaders("), "chat fetch must be authenticated");
        assertTrue(html.substring(clear, clear + 200).contains("authHeaders("), "clear fetch must be authenticated");
        assertEquals(2, count(html, "headers: authHeaders("), "exactly the two /api/* fetches are authenticated");
        assertEquals(0, count(html, "headers: {'Content-Type'"), "no unauthenticated fetch left");
    }

    @Test
    void B1_B2_basePathIsComputedInBrowserWithNoPlaceholderLeft() {
        String html = ChatPageHtml.render("/agent");
        assertEquals(0, count(html, "__BASE_PATH__"), "B1: no __BASE_PATH__ placeholder left");
        assertEquals(1, count(html, "const BASE_PATH = window.location.pathname.replace(/\\/+$/, '');"),
                "B1: exactly one browser-computed BASE_PATH line");
        assertFalse(Pattern.compile("BASE_PATH\\s*=\\s*['\"`]").matcher(html).find(),
                "B1: no server-injected BASE_PATH string literal");
        // B2: render(basePath) keeps its signature for callers (including javaagent) and ignores the parameter.
        assertEquals(html, ChatPageHtml.render(""), "B2: render(\"\") matches render(\"/agent\")");
        assertEquals(html, ChatPageHtml.render("/ops/debug"), "B2: render(\"/ops/debug\") matches render(\"/agent\")");
    }

    @Test
    void C1_1_abortControllerAndSignalPerSend() {
        String html = ChatPageHtml.render("");
        assertTrue(html.contains("new AbortController()"), "C1.1: each send creates an AbortController");
        assertTrue(html.contains("signal: "), "C1.1: fetch passes the AbortSignal");
        assertTrue(html.contains("AbortError"), "C1.1: AbortError takes the stopped branch");
    }

    @Test
    void C1_2_stopButtonAriaLabelAndEscapeKey() {
        String html = ChatPageHtml.render("");
        assertTrue(html.contains("'aria-label', 'Stop generating'")
                        || html.contains("aria-label=\"Stop generating\""),
                "C1.2: stop button sets aria-label=\"Stop generating\"");
        assertTrue(html.contains("'Escape'"), "C1.2: Escape key stops generation");
    }

    @Test
    void C1_3_stoppedNoticeAppendedAfterAbort() {
        String html = ChatPageHtml.render("");
        assertTrue(html.contains("addSystemNotice('Stopped')"), "C1.3: appends Stopped system notice");
    }

    @Test
    void U1_buttonTextsAndSingleEllipsisStopping() {
        String html = ChatPageHtml.render("");
        assertTrue(html.contains("'Send'"), "U1: Send button text");
        assertTrue(html.contains("'Stop'"), "U1: Stop button text");
        assertTrue(html.contains("Stopping\u2026"), "U1: Stopping with single U+2026 ellipsis");
        assertFalse(html.contains("Stopping..."), "U1: must not use three ASCII dots");
    }

    @Test
    void U2_sendStateAndStopGenerationFunctions() {
        String html = ChatPageHtml.render("");
        assertTrue(count(html, "setSendState(") >= 2, "U2: single setSendState() helper defines and updates button state");
        assertTrue(html.contains("data-state"), "U2: button carries data-state");
        assertTrue(count(html, "stopGeneration()") >= 2, "U2: single stopGeneration() action");
    }

    @Test
    void C3_1_viewportMetaCoversNotchAndKeyboard() {
        String html = ChatPageHtml.render("");
        assertTrue(html.contains("viewport-fit=cover"), "C3.1: viewport-fit=cover");
        assertTrue(html.contains("interactive-widget=resizes-content"), "C3.1: interactive-widget=resizes-content");
    }

    @Test
    void C3_2_mobileMediaQueryLayoutAndTouchTargets() {
        String html = ChatPageHtml.render("");
        assertTrue(html.contains("@media (max-width: 640px)"), "C3.2: 640px mobile breakpoint");
        assertTrue(html.contains("100dvh"), "C3.2: 100dvh root height");
        assertTrue(html.contains("safe-area-inset-top"), "C3.2: top safe area inset");
        assertTrue(html.contains("safe-area-inset-bottom"), "C3.2: bottom safe area inset");
        assertTrue(html.contains("font-size: 16px"), "C3.2: 16px input font prevents iOS zoom");
        assertTrue(count(html, "44px") >= 2, "C3.2: send button at least 44x44");
        assertTrue(html.contains(".message-avatar"), "C3.2: hides avatars on phones");
    }

    @Test
    void C3_3_visualViewportResizeScrollsToBottom() {
        String html = ChatPageHtml.render("");
        assertTrue(html.contains("visualViewport"), "C3.3: listens to visualViewport resize");
    }

    @Test
    void C3_4_codeBlocksScrollSidewaysWithMomentum() {
        String html = ChatPageHtml.render("");
        assertTrue(html.contains("white-space: pre"), "C3.4: code blocks do not wrap");
        assertTrue(html.contains("overflow-x: auto"), "C3.4: code blocks scroll sideways");
        assertTrue(html.contains("-webkit-overflow-scrolling: touch"), "C3.4: momentum scrolling");
    }

    @Test
    void dumpRenderedPageWhenRequested() throws Exception {
        String target = System.getProperty("debug.agent.dumpPageTo");
        if (target == null || target.isBlank()) {
            return;
        }
        Path out = Path.of(target);
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        Files.writeString(out, ChatPageHtml.render(""), StandardCharsets.UTF_8);
    }

    @Test
    void identifiersWithUnderscoresAreNotRenderedAsEmphasis() {
        // Tool, metric and env-var names are full of underscores. The renderer used to
        // turn get_build_info into get<em>build</em>info and __init__ into bold "init".
        String html = ChatPageHtml.render("/agent");
        assertTrue(html.contains("t = t.replace(/(?<![\\w>])(__[A-Za-z0-9]+__)(?![\\w<])/g, '<code>$1</code>');"));
        assertTrue(html.contains("t = t.replace(/(?<![\\w>])__([^_]+)__(?!\\w)/g, '<strong>$1</strong>');"));
        assertTrue(html.contains("t = t.replace(/(?<![\\w>])_([^_]+)_(?!\\w)/g, '<em>$1</em>');"));
        assertFalse(html.contains("t = t.replace(/__([^_]+)__/g, '<strong>$1</strong>');"));
        assertFalse(html.contains("(?<!_)_([^_]+)_(?!_)/g"));
    }

    private static int count(String haystack, String needle) {
        int count = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) {
            count++;
        }
        return count;
    }
}
