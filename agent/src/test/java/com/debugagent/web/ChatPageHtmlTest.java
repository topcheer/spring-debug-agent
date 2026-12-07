package com.debugagent.web;

import org.junit.jupiter.api.Test;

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
    void basePathIsSubstitutedExactlyOnce() {
        assertEquals(0, count(ChatPageHtml.render("/agent"), "__BASE_PATH__"));
        assertTrue(ChatPageHtml.render("/ops/debug").contains("const BASE_PATH = '/ops/debug';"));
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
