// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.spi.LlmClient.LlmException;
import dev.amritap.purrsist.spi.LlmClient.LlmRequest;
import dev.amritap.purrsist.spi.LlmClient.LlmResponse;
import dev.amritap.purrsist.spi.LlmClient.ToolOutcome;
import dev.amritap.purrsist.spi.LlmClient.ToolSpec;
import dev.amritap.purrsist.spi.LlmClient.Turn;
import dev.amritap.purrsist.spi.ToolStatus;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** Talks to a fake Chat Completions server on localhost, shaped like Groq's real answers. */
public class OpenAiCompatibleClientTest {

    /** A real Groq answer (2026-12), trimmed: note the extra "reasoning" field. */
    private static final String TOOL_CALL_ANSWER = """
            {"choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant",
              "reasoning":"I should train first.",
              "tool_calls":[{"id":"fc_1","type":"function",
                "function":{"name":"run_script","arguments":"{\\"script\\":\\"train\\",\\"args\\":{\\"lr\\":0.01}}"}}]}}],
             "usage":{"prompt_tokens":150,"completion_tokens":40,"total_tokens":190}}
            """;

    private record Exchange(String path, String authorization, JsonNode body) {
    }

    private HttpServer server;
    private final List<Exchange> received = new ArrayList<>();
    private final Deque<Object[]> replies = new ArrayDeque<>();

    @Before
    public void startFakeServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            byte[] in = ex.getRequestBody().readAllBytes();
            received.add(new Exchange(ex.getRequestURI().getPath(),
                    ex.getRequestHeaders().getFirst("Authorization"), Json.parse(in)));
            Object[] reply = replies.isEmpty() ? new Object[] {500, "{}"} : replies.poll();
            byte[] out = ((String) reply[1]).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders((Integer) reply[0], out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
    }

    @After
    public void stop() {
        server.stop(0);
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/openai/v1/";
    }

    private OpenAiCompatibleClient client(String key) {
        return new OpenAiCompatibleClient(baseUrl(), "test-model", key, new long[] {0, 0});
    }

    private static LlmRequest goalOnly() {
        ObjectNode schema = Json.object().put("type", "object");
        schema.putObject("properties").putObject("script").put("type", "string");
        return new LlmRequest("system prompt", "find best lr", List.of(),
                List.of(new ToolSpec("run_script", "runs scripts", schema)));
    }

    @Test
    public void sendsChatCompletionsWithToolsAndParsesToolCalls() throws Exception {
        replies.add(new Object[] {200, TOOL_CALL_ANSWER});
        LlmResponse response = client("sk-test").next(goalOnly());

        Exchange sent = received.get(0);
        assertEquals("/openai/v1/chat/completions", sent.path());
        assertEquals("Bearer sk-test", sent.authorization());
        assertEquals("test-model", sent.body().path("model").asText());
        assertEquals("system", sent.body().path("messages").path(0).path("role").asText());
        assertEquals("Goal: find best lr", sent.body().path("messages").path(1).path("content").asText());
        JsonNode tool = sent.body().path("tools").path(0);
        assertEquals("function", tool.path("type").asText());
        assertEquals("run_script", tool.path("function").path("name").asText());
        assertEquals("string", tool.path("function").path("parameters").path("properties").path("script")
                .path("type").asText());

        assertEquals(1, response.toolCalls().size());
        assertEquals("run_script", response.toolCalls().get(0).name());
        assertEquals(0.01, response.toolCalls().get(0).args().path("args").path("lr").asDouble(), 1e-12);
        assertEquals("", response.text());
        assertEquals(190, response.tokens());
    }

    @Test
    public void noKeyMeansNoAuthorizationHeader() throws Exception {
        replies.add(new Object[] {200, "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\","
                + "\"content\":\"All done.\"}}]}"});
        LlmResponse response = client(null).next(goalOnly());
        assertNull(received.get(0).authorization());
        assertTrue(response.toolCalls().isEmpty());
        assertEquals("All done.", response.text());
        assertEquals("no usage reported means 0, not an error", 0, response.tokens());
    }

    @Test
    public void historyRepliesToEachToolCallByIdWithoutNameFields() throws Exception {
        LlmResponse earlier = OpenAiCompatibleClient.parseResponse(Json.parse(TOOL_CALL_ANSWER));
        LlmRequest request = new LlmRequest("system", "goal",
                List.of(new Turn(earlier, List.of(new ToolOutcome("run_script", ToolStatus.FAILED, null, "exit 2")))),
                List.of());
        JsonNode messages = OpenAiCompatibleClient.buildRequestBody("m", request).path("messages");

        JsonNode assistant = messages.path(2);
        assertEquals("assistant", assistant.path("role").asText());
        assertTrue(assistant.path("content").isNull());
        assertFalse("provider-specific fields are not sent back", assistant.has("reasoning"));
        assertEquals("fc_1", assistant.path("tool_calls").path(0).path("id").asText());
        assertEquals("{\"script\":\"train\",\"args\":{\"lr\":0.01}}",
                assistant.path("tool_calls").path(0).path("function").path("arguments").asText());

        JsonNode toolMessage = messages.path(3);
        assertEquals("tool", toolMessage.path("role").asText());
        assertEquals("fc_1", toolMessage.path("tool_call_id").asText());
        assertFalse("Groq refuses messages[].name", toolMessage.has("name"));
        JsonNode content = Json.parse(toolMessage.path("content").asText());
        assertEquals("FAILED", content.path("status").asText());
        assertEquals("exit 2", content.path("reason").asText());
        assertFalse(OpenAiCompatibleClient.buildRequestBody("m", request).has("tools"));
    }

    @Test
    public void rateLimitIsRetriedThenSucceeds() throws Exception {
        replies.add(new Object[] {429, "{\"error\":{\"message\":\"slow down\"}}"});
        replies.add(new Object[] {503, "busy"});
        replies.add(new Object[] {200, TOOL_CALL_ANSWER});
        assertEquals(1, client("k").next(goalOnly()).toolCalls().size());
        assertEquals(3, received.size());
    }

    @Test
    public void serversRetryAfterIsHonouredButCapped() {
        assertEquals(2_000, LlmHttp.waitMillis(2_000, null));
        assertEquals("Groq: 'try again in 2.955s'", 2_955, LlmHttp.waitMillis(2_000, "2.955"));
        assertEquals(8_000, LlmHttp.waitMillis(8_000, "1"));
        assertEquals(LlmHttp.MAX_WAIT_MILLIS, LlmHttp.waitMillis(0, "3600"));
        assertEquals(500, LlmHttp.waitMillis(500, "Wed, 21 Oct 2026 07:28:00 GMT"));
    }

    @Test
    public void refusedRequestIsAnLlmExceptionWithTheReasonButNoKey() {
        replies.add(new Object[] {400, "{\"error\":{\"message\":\"model not found\"}}"});
        LlmException e = assertThrows(LlmException.class, () -> client("sk-secret-123").next(goalOnly()));
        assertTrue(e.getMessage().contains("model not found"));
        assertFalse(e.getMessage().contains("sk-secret-123"));
        assertEquals("4xx is not retried", 1, received.size());
    }

    @Test
    public void badModelOutputPausesTheRunInsteadOfEndingIt() {
        assertThrows(LlmException.class, () -> OpenAiCompatibleClient.parseResponse(Json.parse("""
                {"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[
                  {"id":"x","type":"function","function":{"name":"run_script","arguments":"{not json"}}]}}]}
                """)));
        assertThrows("a cut-off answer must not look finished", LlmException.class,
                () -> OpenAiCompatibleClient.parseResponse(Json.parse("""
                        {"choices":[{"finish_reason":"length","message":{"content":"The best lr is"}}]}
                        """)));
        assertThrows(LlmException.class, () -> OpenAiCompatibleClient.parseResponse(Json.parse("{\"error\":{}}")));
    }

    @Test
    public void keyIsOnlySentOverHttpsOrToThisMachine() {
        assertEquals("https://api.groq.com/openai/v1/chat/completions",
                OpenAiCompatibleClient.endpoint("https://api.groq.com/openai/v1", true).toString());
        assertEquals("http://localhost:11434/v1/chat/completions",
                OpenAiCompatibleClient.endpoint("http://localhost:11434/v1/", false).toString());
        OpenAiCompatibleClient.endpoint("http://127.0.0.1:8000/v1", true);
        OpenAiCompatibleClient.endpoint("http://[::1]:8000/v1", true);
        assertThrows(IllegalArgumentException.class, () -> OpenAiCompatibleClient.endpoint("http://example.com/v1", true));
        assertThrows(IllegalArgumentException.class, () -> OpenAiCompatibleClient.endpoint("ftp://example.com", false));
        assertThrows(IllegalArgumentException.class, () -> OpenAiCompatibleClient.endpoint("api.groq.com", false));
        assertThrows(IllegalArgumentException.class,
                () -> OpenAiCompatibleClient.endpoint("https://user:pw@example.com/v1", false));
    }
}
