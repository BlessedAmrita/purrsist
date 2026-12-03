// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.spi.LlmClient;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Any server that speaks OpenAI's Chat Completions API with function calling:
 * Groq (https://api.groq.com/openai/v1), OpenAI (https://api.openai.com/v1) and
 * Ollama on your own machine (http://localhost:11434/v1, no key).
 *
 * Function calling in this API:
 *   - we send the conversation as "messages" and our tools as "tools";
 *   - the model answers with message.tool_calls, each with an id and its arguments
 *     as a JSON *string*;
 *   - we send each outcome back as a {"role":"tool","tool_call_id":...} message, right
 *     after the assistant message that asked for it.
 *
 * The assistant message is rebuilt from role, content and tool_calls rather than
 * echoed whole: providers add their own fields (Groq adds "reasoning") that another
 * server, or a later version, may refuse to receive back.
 */
public final class OpenAiCompatibleClient implements LlmClient {

    private static final long[] BACKOFF_MILLIS = {2_000, 8_000};

    private final URI endpoint;
    private final String model;
    private final String apiKey;
    private final HttpClient http;
    private final long[] backoffMillis;

    /** @param apiKey null for servers that need none, such as Ollama */
    public OpenAiCompatibleClient(String baseUrl, String model, String apiKey) {
        this(baseUrl, model, apiKey, BACKOFF_MILLIS);
    }

    OpenAiCompatibleClient(String baseUrl, String model, String apiKey, long[] backoffMillis) {
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("A model name is required");
        }
        this.endpoint = endpoint(baseUrl, apiKey != null);
        this.model = model;
        this.apiKey = apiKey;
        this.backoffMillis = backoffMillis.clone();
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    }

    /**
     * {baseUrl}/chat/completions. A key is only ever sent over https, or over plain http to
     * this machine (Ollama): on any other http address anyone on the way could read it.
     */
    public static URI endpoint(String baseUrl, boolean sendsKey) {
        URI base;
        try {
            base = new URI(baseUrl == null ? "" : baseUrl.strip());
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("baseUrl is not a valid URL: " + baseUrl, e);
        }
        String scheme = base.getScheme() == null ? "" : base.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !scheme.equals("http") || base.getHost() == null) {
            throw new IllegalArgumentException("baseUrl must look like https://host/v1, got: " + baseUrl);
        }
        if (base.getRawQuery() != null || base.getRawFragment() != null || base.getRawUserInfo() != null) {
            throw new IllegalArgumentException("baseUrl must not contain a query, fragment or user:password: " + baseUrl);
        }
        if (scheme.equals("http") && sendsKey && !isLoopback(base.getHost())) {
            throw new IllegalArgumentException("Refusing to send an API key over plain http to " + base.getHost()
                    + ": use https (plain http is only allowed for this machine, e.g. Ollama)");
        }
        String path = base.getRawPath() == null ? "" : base.getRawPath().replaceAll("/+$", "");
        return base.resolve(path + "/chat/completions");
    }

    private static boolean isLoopback(String host) {
        if (host.equalsIgnoreCase("localhost")) {
            return true;
        }
        // Only literal addresses are looked at: a name could resolve differently later.
        if (!host.matches("[0-9.]+|\\[[0-9a-fA-F:.]+]")) {
            return false;
        }
        try {
            return InetAddress.getByName(host.replace("[", "").replace("]", "")).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false; // not a usable literal address, so certainly not this machine
        }
    }

    @Override
    public LlmResponse next(LlmRequest request) throws LlmException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.compact(buildRequestBody(model, request))));
        if (apiKey != null) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        return parseResponse(LlmHttp.postWithRetries(http, builder.build(), endpoint.getHost(), backoffMillis));
    }

    static ObjectNode buildRequestBody(String model, LlmRequest request) {
        ObjectNode body = Json.object();
        body.put("model", model);
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", request.systemPrompt());
        messages.addObject().put("role", "user").put("content", "Goal: " + request.goal());

        for (int t = 0; t < request.history().size(); t++) {
            Turn turn = request.history().get(t);
            List<String> ids = addAssistantMessage(messages, turn.modelResponse(), t);
            for (int i = 0; i < turn.outcomes().size(); i++) {
                // No "name" field: Groq refuses messages[].name with HTTP 400.
                messages.addObject().put("role", "tool").put("tool_call_id", ids.get(i))
                        .put("content", Json.compact(turn.outcomes().get(i).asJson()));
            }
        }

        if (!request.tools().isEmpty()) {
            ArrayNode tools = body.putArray("tools");
            for (ToolSpec spec : request.tools()) {
                ObjectNode function = tools.addObject().put("type", "function").putObject("function");
                function.put("name", spec.name());
                function.put("description", spec.description());
                function.set("parameters", spec.parametersSchema());
            }
        }
        return body;
    }

    /** Adds the model's earlier answer and returns its tool call ids, in call order. */
    private static List<String> addAssistantMessage(ArrayNode messages, LlmResponse response, int turn) {
        ObjectNode message = messages.addObject().put("role", "assistant");
        if (response.text() == null || response.text().isEmpty()) {
            message.putNull("content");
        } else {
            message.put("content", response.text());
        }
        List<String> ids = new ArrayList<>();
        if (response.toolCalls().isEmpty()) {
            return ids;
        }
        JsonNode recorded = response.raw() == null ? Json.object() : response.raw().path("tool_calls");
        ArrayNode calls = message.putArray("tool_calls");
        for (int i = 0; i < response.toolCalls().size(); i++) {
            ToolCall call = response.toolCalls().get(i);
            // The provider's own id when we have it; otherwise one that is unique in this conversation.
            String id = recorded.path(i).path("id").asText("call_" + turn + "_" + i);
            ids.add(id);
            ObjectNode c = calls.addObject().put("id", id).put("type", "function");
            c.putObject("function").put("name", call.name()).put("arguments", Json.compact(call.args()));
        }
        return ids;
    }

    static LlmResponse parseResponse(JsonNode json) throws LlmException {
        JsonNode choice = json.path("choices").path(0);
        JsonNode message = choice.path("message");
        if (!message.isObject()) {
            throw new LlmException("The model returned no answer: " + LlmHttp.snippet(Json.compact(json)));
        }
        String finish = choice.path("finish_reason").asText("");
        if (finish.equals("length") || finish.equals("content_filter")) {
            // A cut-off answer with no tool calls would otherwise look like "finished" and end the run.
            throw new LlmException("The model's answer was cut off (finish_reason=" + finish + ")");
        }
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode call : message.path("tool_calls")) {
            String name = call.path("function").path("name").asText();
            String arguments = call.path("function").path("arguments").asText("");
            JsonNode args;
            try {
                args = arguments.isBlank() ? Json.object() : Json.parse(arguments);
            } catch (IllegalArgumentException e) {
                throw new LlmException("The model sent arguments for '" + name + "' that are not valid JSON: "
                        + LlmHttp.snippet(arguments), e);
            }
            if (!args.isObject()) {
                throw new LlmException("The model sent arguments for '" + name + "' that are not a JSON object");
            }
            calls.add(new ToolCall(name, args));
        }
        String text = message.path("content").isTextual() ? message.path("content").asText().strip() : "";
        long tokens = json.path("usage").path("total_tokens").asLong(0);
        return new LlmResponse(List.copyOf(calls), text, message, tokens);
    }
}
