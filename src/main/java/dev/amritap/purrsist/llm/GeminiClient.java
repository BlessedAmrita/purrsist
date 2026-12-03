// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.spi.LlmClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Talks to Google's Gemini API (generateContent) over plain HTTP.
 *
 * No SDK on purpose: the request and response are short JSON, and writing them
 * by hand shows exactly how function calling works:
 *   - we send the goal, the history and a list of "functionDeclarations" (our tools);
 *   - the model replies with "functionCall" parts (tool name + args) or plain text;
 *   - we send tool outcomes back as "functionResponse" parts.
 *
 * The model's own reply is stored raw in the log and sent back unchanged in later
 * requests. Thinking models attach signatures to their replies and expect to get
 * them back exactly, so rebuilding the reply ourselves could break them.
 *
 * Retries: see LlmHttp. A refused request becomes an LlmException, which pauses the
 * run (it stays resumable). It does not fail it.
 */
public final class GeminiClient implements LlmClient {

    private static final String BASE = "https://generativelanguage.googleapis.com/v1beta/";
    private static final long[] BACKOFF_MILLIS = {2_000, 8_000};

    private final String model;
    private final String apiKey;
    private final HttpClient http;

    public GeminiClient(String model, String apiKey) {
        if (!model.matches("[A-Za-z0-9._/-]+")) {
            throw new IllegalArgumentException("Suspicious model name: " + model);
        }
        this.model = model.startsWith("models/") ? model : "models/" + model;
        this.apiKey = apiKey;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    }

    @Override
    public LlmResponse next(LlmRequest request) throws LlmException {
        HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(BASE + model + ":generateContent"))
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(Json.compact(buildRequestBody(request))))
                .build();
        return parseResponse(LlmHttp.postWithRetries(http, httpRequest, "Gemini", BACKOFF_MILLIS));
    }

    static ObjectNode buildRequestBody(LlmRequest request) {
        ObjectNode body = Json.object();
        body.putObject("systemInstruction").putArray("parts").addObject().put("text", request.systemPrompt());

        ArrayNode contents = body.putArray("contents");
        ObjectNode goal = contents.addObject();
        goal.put("role", "user");
        goal.putArray("parts").addObject().put("text", "Goal: " + request.goal());

        for (Turn turn : request.history()) {
            contents.add(modelContent(turn.modelResponse()));
            if (!turn.outcomes().isEmpty()) {
                ObjectNode results = contents.addObject();
                results.put("role", "user");
                ArrayNode parts = results.putArray("parts");
                for (ToolOutcome outcome : turn.outcomes()) {
                    ObjectNode fr = parts.addObject().putObject("functionResponse");
                    fr.put("name", outcome.toolName());
                    fr.set("response", outcome.asJson());
                }
            }
        }

        ArrayNode declarations = body.putArray("tools").addObject().putArray("functionDeclarations");
        for (ToolSpec spec : request.tools()) {
            ObjectNode d = declarations.addObject();
            d.put("name", spec.name());
            d.put("description", spec.description());
            // Gemini rejects an OBJECT schema with no properties, so a tool without
            // arguments (common for MCP tools) is declared without parameters.
            if (spec.parametersSchema().path("properties").size() > 0) {
                d.set("parameters", spec.parametersSchema());
            }
        }
        return body;
    }

    private static ObjectNode modelContent(LlmResponse response) {
        if (response.raw() != null && response.raw().isObject() && response.raw().has("parts")) {
            ObjectNode raw = (ObjectNode) response.raw().deepCopy();
            raw.put("role", "model");
            return raw;
        }
        ObjectNode content = Json.object();
        content.put("role", "model");
        ArrayNode parts = content.putArray("parts");
        if (response.text() != null && !response.text().isBlank()) {
            parts.addObject().put("text", response.text());
        }
        for (ToolCall call : response.toolCalls()) {
            ObjectNode fc = parts.addObject().putObject("functionCall");
            fc.put("name", call.name());
            fc.set("args", call.args());
        }
        return content;
    }

    static LlmResponse parseResponse(JsonNode json) throws LlmException {
        JsonNode candidate = json.path("candidates").path(0);
        JsonNode content = candidate.path("content");
        if (!content.isObject()) {
            throw new LlmException("Gemini returned no answer (finishReason="
                    + candidate.path("finishReason").asText("none") + ", promptFeedback="
                    + json.path("promptFeedback") + ")");
        }
        List<ToolCall> calls = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        for (JsonNode part : content.path("parts")) {
            if (part.has("functionCall")) {
                JsonNode fc = part.get("functionCall");
                calls.add(new ToolCall(fc.path("name").asText(),
                        fc.path("args").isObject() ? fc.get("args") : Json.object()));
            } else if (part.has("text") && !part.path("thought").asBoolean(false)) {
                text.append(part.get("text").asText());
            }
        }
        long tokens = json.path("usageMetadata").path("totalTokenCount").asLong(0);
        return new LlmResponse(List.copyOf(calls), text.toString().strip(), content, tokens);
    }
}
