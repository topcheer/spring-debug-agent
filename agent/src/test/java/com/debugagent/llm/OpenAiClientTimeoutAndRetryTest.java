package com.debugagent.llm;

import com.debugagent.autoconfigure.DebugAgentAutoConfiguration;
import com.debugagent.llm.model.ChatMessage;
import com.debugagent.llm.model.ChatRequest;
import com.debugagent.llm.model.TokenUsage;
import com.debugagent.llm.model.ToolCall;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAiClientTimeoutAndRetryTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    private static ChatRequest sampleRequest() {
        ChatRequest req = new ChatRequest();
        req.setModel("test-model");
        req.setMessages(List.of(ChatMessage.user("hi")));
        return req;
    }

    private static boolean hasTimeoutCause(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof HttpTimeoutException) {
                return true;
            }
            if (cur.getMessage() != null && cur.getMessage().toLowerCase().contains("timed out")) {
                return true;
            }
        }
        return false;
    }

    @Test
    void configuredRequestTimeoutIsHonoredForNonStreamingAndStreaming() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try {
                Thread.sleep(2500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            byte[] body = ("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"slow\"}}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        int port = server.getAddress().getPort();

        // 1-second timeout, 0 retries: must time out well before the 2.5s server delay.
        OpenAiClient client = new OpenAiClient("http://127.0.0.1:" + port + "/v1", "test-key", 1, 0, 10, 10);

        long start = System.currentTimeMillis();
        Exception err = assertThrows(Exception.class, () -> client.chatCompletion(sampleRequest()));
        long elapsed = System.currentTimeMillis() - start;
        assertTrue(hasTimeoutCause(err), "expected timeout error, got: " + err);
        assertTrue(elapsed < 2300, "request should time out near 1s, took " + elapsed + "ms");

        AtomicReference<Throwable> streamErr = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        long streamStart = System.currentTimeMillis();
        client.chatCompletionStreamRaw(sampleRequest(), new OpenAiClient.StreamHandler() {
            @Override
            public void onContent(String content) {}

            @Override
            public void onComplete(List<ToolCall> toolCalls, String finishReason, TokenUsage usage) {
                latch.countDown();
            }

            @Override
            public void onError(Throwable error) {
                streamErr.set(error);
                latch.countDown();
            }
        });
        assertTrue(latch.await(5, TimeUnit.SECONDS), "stream callback did not complete");
        long streamElapsed = System.currentTimeMillis() - streamStart;
        assertNotNull(streamErr.get(), "streaming request should fail with timeout");
        assertTrue(hasTimeoutCause(streamErr.get()), "expected timeout error, got: " + streamErr.get());
        assertTrue(streamElapsed < 2300, "streaming request should time out near 1s, took " + streamElapsed + "ms");
    }

    @Test
    void autoConfigurationWiresRetryAndTimeoutPropertiesToOpenAiClient() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            hits.incrementAndGet();
            byte[] body = "{\"error\":\"temporary failure\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        int port = server.getAddress().getPort();

        new ApplicationContextRunner()
                .withPropertyValues(
                        "debug-agent.llm.base-url=http://127.0.0.1:" + port + "/v1",
                        "debug-agent.llm.api-key=test-key",
                        "debug-agent.llm.timeout-seconds=1",
                        "debug-agent.llm.max-retries=0",
                        "debug-agent.llm.retry-base-delay-ms=10",
                        "debug-agent.llm.retry-max-delay-ms=20")
                .withUserConfiguration(DebugAgentAutoConfiguration.class)
                .run(context -> {
                    OpenAiClient client = context.getBean(OpenAiClient.class);
                    assertThrows(Exception.class, () -> client.chatCompletion(sampleRequest()));
                    assertEquals(1, hits.get(),
                            "max-retries=0 must issue exactly 1 attempt (not default 3 retries = 4 attempts)");
                });
    }
}
