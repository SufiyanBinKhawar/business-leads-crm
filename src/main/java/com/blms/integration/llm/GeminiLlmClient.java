package com.blms.integration.llm;

import com.blms.exception.IntegrationException;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * GeminiLlmClient realizes LLMClient (UC09). Added by CONFLICTS.md I-006 as a second LLM vendor next to
 * OpenAiLlmClient, so UC09 can run live on a free Google Gemini key. Chosen by AppContext when only
 * gemini.apiKey is configured.
 * GoF Adapter: turns Gemini's OpenAI-compatible Chat Completions API
 * ({@code POST https://generativelanguage.googleapis.com/v1beta/openai/chat/completions}) into
 * LLMClient.complete(prompt).
 * Model routing (private): Gemini's free limits are counted per model, so the client tries the configured models
 * in order. On 429 (quota), 5xx (overloaded), a timeout or an unknown / retired model it moves on to the next one, and it
 * starts the next call at the model that last worked. It throws only when every model has failed.
 */
public class GeminiLlmClient implements LLMClient {

    /**
     * Default routing order when gemini.models is blank. Tested with a free key on 2026-11-29: the flash-lite models
     * answer in about 1-2 s; the bigger flash models took 70-90 s, so they come last as a fallback.
     */
    public static final String DEFAULT_MODELS = "gemini-3.5-flash-lite,gemini-3.1-flash-lite,gemini-2.5-flash-lite,"
            + "gemini-3.6-flash,gemini-3.7-flash,gemini-3.8-flash";
    private static final String DEFAULT_ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(40);

    private final String apiKey;
    private final List<String> models;
    private final String endpoint;
    private final Duration timeout;
    /** Index of the model that answered last; the next call starts there. */
    private volatile int current;

    public GeminiLlmClient(String apiKey, String models) {
        this(apiKey, models, DEFAULT_ENDPOINT);
    }

    public GeminiLlmClient(String apiKey, String models, String endpoint) {
        this(apiKey, models, endpoint, DEFAULT_TIMEOUT);
    }

    /** Tests use a short per-model timeout. */
    GeminiLlmClient(String apiKey, String models, String endpoint, Duration timeout) {
        this.apiKey = apiKey;
        this.models = parse(models == null || models.isBlank() ? DEFAULT_MODELS : models);
        this.endpoint = endpoint;
        this.timeout = timeout;
    }

    /**
     * SD09 steps 10-11. Returns "subject line\n\nbody". Every model failing -> IntegrationException (UC09
     * extension: the draft is reported as failed at the end of the batch). A bad key stops at once.
     */
    @Override
    public String complete(String prompt) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IntegrationException("LLM API failure: the Gemini API key is missing - set gemini.apiKey");
        }
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        int start = current;
        List<String> tried = new ArrayList<>();
        for (int i = 0; i < models.size(); i++) {
            int index = (start + i) % models.size();
            String model = models.get(index);
            HttpResponse<String> response = send(http, model, prompt);
            if (response == null) {
                tried.add(model + " timeout");                  // slow model -> next one
                continue;
            }
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                current = index;
                return contentOf(response.body());
            }
            if (status == 401 || status == 403) {
                throw new IntegrationException("LLM API failure (HTTP " + status + ") - Gemini rejected the API key, "
                        + "check gemini.apiKey");
            }
            if (!routable(status, response.body())) {
                throw new IntegrationException("LLM API failure (HTTP " + status + ")" + detail(response.body()));
            }
            tried.add(model + " HTTP " + status);                // quota / overloaded / unknown model -> next one
        }
        throw new IntegrationException("LLM API failure (HTTP 429) - every Gemini model is busy, slow or out of "
                + "free quota, try again later (" + String.join(", ", tried) + ")");
    }

    public List<String> getModels() { return models; }

    // ------------------------------------------------------------------ private helpers

    /** One attempt on one model; null = timed out (the caller tries the next model). */
    private HttpResponse<String> send(HttpClient http, String model, String prompt) {
        JsonObject message = new JsonObject();
        message.addProperty("role", "user");
        message.addProperty("content", prompt);
        JsonArray messages = new JsonArray();
        messages.add(message);
        JsonObject payload = new JsonObject();
        payload.addProperty("model", model);
        payload.add("messages", messages);
        payload.addProperty("temperature", 0.7);
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(timeout)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                .build();
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException e) {
            return null;
        } catch (IOException e) {
            throw new IntegrationException("LLM API failure: cannot reach the LLM service", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IntegrationException("LLM API failure: generation was cancelled", e);
        }
    }

    /** 429 quota, 5xx overloaded, 404 retired model, or a 400 that names the model -> try the next model. */
    private static boolean routable(int status, String body) {
        if (status == 429 || status == 404 || status >= 500) {
            return true;
        }
        return status == 400 && body != null && body.toLowerCase(Locale.ROOT).contains("model");
    }

    private static String detail(String body) {
        try {
            JsonElement root = JsonParser.parseString(body == null ? "" : body);
            if (root.isJsonArray() && !root.getAsJsonArray().isEmpty()) {
                root = root.getAsJsonArray().get(0);                // Gemini sometimes wraps the error in [ ]
            }
            JsonElement err = root.isJsonObject() ? root.getAsJsonObject().get("error") : null;
            if (err != null && err.isJsonObject()) {
                JsonElement message = err.getAsJsonObject().get("message");
                if (message != null && message.isJsonPrimitive()) {
                    return " - " + message.getAsString();
                }
            }
        } catch (JsonParseException | IllegalStateException e) {
            // not JSON - the status code alone is reported
        }
        return "";
    }

    /** choices[0].message.content, null-safe. */
    private static String contentOf(String body) {
        try {
            JsonElement root = JsonParser.parseString(body == null ? "" : body);
            if (root.isJsonObject()) {
                JsonElement choices = root.getAsJsonObject().get("choices");
                if (choices != null && choices.isJsonArray() && !choices.getAsJsonArray().isEmpty()
                        && choices.getAsJsonArray().get(0).isJsonObject()) {
                    JsonElement msg = choices.getAsJsonArray().get(0).getAsJsonObject().get("message");
                    if (msg != null && msg.isJsonObject()) {
                        JsonElement content = msg.getAsJsonObject().get("content");
                        if (content != null && content.isJsonPrimitive() && !content.getAsString().isBlank()) {
                            return content.getAsString().trim();
                        }
                    }
                }
            }
        } catch (JsonParseException | IllegalStateException e) {
            throw new IntegrationException("LLM API failure: unexpected response", e);
        }
        throw new IntegrationException("LLM API failure: the response contained no text");
    }

    private static List<String> parse(String csv) {
        List<String> out = new ArrayList<>();
        for (String m : csv.split(",")) {
            String t = m.trim().replaceFirst("^models/", "");
            if (!t.isEmpty() && !out.contains(t)) {
                out.add(t);
            }
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("gemini.models lists no model");
        }
        return out;
    }
}
