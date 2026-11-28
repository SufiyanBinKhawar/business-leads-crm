package com.blms.integration.llm;

import com.blms.exception.IntegrationException;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UC09 / SD09 steps 10-11 with the Gemini adapter and its model routing (CONFLICTS.md I-006), against a local HTTP
 * server shaped like Gemini's OpenAI-compatible chat/completions - no internet, no quota.
 */
class GeminiLlmClientTest {

    private static final String PATH = "/v1beta/openai/chat/completions";
    private static final String OK = """
            {"choices":[{"index":0,"message":{"role":"assistant","content":"  Subject line\\n\\nHello there  "}}]}""";

    private HttpServer server;
    private final List<String> modelsCalled = new CopyOnWriteArrayList<>();
    private final AtomicReference<String> auth = new AtomicReference<>();

    /** Fake Gemini: the status for each model comes from the map (200 = success); unknown models get 404. */
    private String serve(Map<String, Integer> statusByModel, String errorBody) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(PATH, ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String model = JsonParser.parseString(body).getAsJsonObject().get("model").getAsString();
            modelsCalled.add(model);
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            int status = statusByModel.getOrDefault(model, 404);
            if (status == 999) {                                    // "slow" model: answers after the timeout
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                status = 200;
            }
            byte[] out = (status == 200 ? OK : errorBody).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, out.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(out);
            }
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());   // a slow answer must not block
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + PATH;
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void firstModelAnswersWithTheTrimmedDraft() throws IOException {
        String url = serve(Map.of("m1", 200), "{}");
        GeminiLlmClient llm = new GeminiLlmClient("key-1", "m1, m2", url);
        assertEquals("Subject line\n\nHello there", llm.complete("Write an email"));
        assertEquals(List.of("m1"), modelsCalled);
        assertEquals("Bearer key-1", auth.get());
    }

    @Test
    void routesPastQuotaOverloadAndRetiredModelsThenStartsAtTheWorkingOne() throws IOException {
        String url = serve(Map.of("busy", 429, "down", 503, "ok", 200), "{\"error\":{\"code\":429}}");
        GeminiLlmClient llm = new GeminiLlmClient("key", "busy,down,retired,ok", url);
        assertEquals("Subject line\n\nHello there", llm.complete("p1"));
        assertEquals(List.of("busy", "down", "retired", "ok"), modelsCalled);

        modelsCalled.clear();
        llm.complete("p2");
        assertEquals(List.of("ok"), modelsCalled);                  // remembers the model that last worked
    }

    @Test
    void wrapsAroundTheListFromTheRememberedModel() throws IOException {
        Map<String, Integer> status = new java.util.concurrent.ConcurrentHashMap<>(Map.of("a", 429, "b", 200));
        String url = serve(status, "{}");
        GeminiLlmClient llm = new GeminiLlmClient("key", "a,b", url);
        llm.complete("p1");                                         // a 429 -> b ok; current = b
        status.put("a", 200);
        status.put("b", 429);
        modelsCalled.clear();
        llm.complete("p2");
        assertEquals(List.of("b", "a"), modelsCalled);              // starts at b, wraps to a
    }

    @Test
    void aModelThatIsTooSlowIsSkippedLikeABusyOne() throws IOException {
        String url = serve(Map.of("slow", 999, "fast", 200), "{}");
        GeminiLlmClient llm = new GeminiLlmClient("key", "slow,fast", url, java.time.Duration.ofMillis(300));
        assertEquals("Subject line\n\nHello there", llm.complete("p"));
        assertEquals(List.of("slow", "fast"), modelsCalled);
    }

    @Test
    void everyModelOutOfQuotaIsOneFailureNamingTheModels() throws IOException {
        String url = serve(Map.of("a", 429, "b", 429), "{}");
        IntegrationException e = assertThrows(IntegrationException.class,
                () -> new GeminiLlmClient("key", "a,b", url).complete("p"));
        assertTrue(e.getMessage().contains("HTTP 429"));
        assertTrue(e.getMessage().contains("a HTTP 429, b HTTP 429"));
    }

    @Test
    void badKeyStopsAtOnceAndOtherErrorsAreNotRouted() throws IOException {
        String url = serve(Map.of("a", 403, "b", 200), "{}");
        IntegrationException e = assertThrows(IntegrationException.class,
                () -> new GeminiLlmClient("key", "a,b", url).complete("p"));
        assertTrue(e.getMessage().contains("gemini.apiKey"));
        assertEquals(List.of("a"), modelsCalled);
        server.stop(0);

        modelsCalled.clear();
        String url2 = serve(Map.of("a", 400, "b", 200),
                "[{\"error\":{\"code\":400,\"message\":\"Invalid temperature\"}}]");
        IntegrationException bad = assertThrows(IntegrationException.class,
                () -> new GeminiLlmClient("key", "a,b", url2).complete("p"));
        assertTrue(bad.getMessage().contains("Invalid temperature"));
        assertEquals(List.of("a"), modelsCalled);
        server.stop(0);

        modelsCalled.clear();
        String url3 = serve(Map.of("a", 400, "b", 200), "{\"error\":{\"message\":\"model a is not found\"}}");
        assertEquals("Subject line\n\nHello there", new GeminiLlmClient("key", "a,b", url3).complete("p"));
    }

    @Test
    void emptyAnswerNoNetworkBlankKeyAndDefaultsAreHandled() throws IOException {
        int closedPort;
        try (ServerSocket s = new ServerSocket(0)) {
            closedPort = s.getLocalPort();
        }
        IntegrationException e = assertThrows(IntegrationException.class,
                () -> new GeminiLlmClient("key", "a", "http://127.0.0.1:" + closedPort + PATH).complete("p"));
        assertTrue(e.getMessage().contains("cannot reach"));
        assertThrows(IntegrationException.class, () -> new GeminiLlmClient(" ", "a").complete("p"));
        assertEquals(List.of("gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-2.5-flash-lite",
                "gemini-3.6-flash", "gemini-3.7-flash", "gemini-3.8-flash"), new GeminiLlmClient("key", "").getModels());
        assertEquals(List.of("x", "y"), new GeminiLlmClient("key", " models/x , y, x ").getModels());
    }
}
