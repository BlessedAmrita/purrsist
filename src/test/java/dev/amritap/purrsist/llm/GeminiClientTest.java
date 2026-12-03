// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.spi.LlmClient.LlmRequest;
import dev.amritap.purrsist.spi.LlmClient.LlmResponse;
import dev.amritap.purrsist.spi.LlmClient.ToolOutcome;
import dev.amritap.purrsist.spi.LlmClient.ToolSpec;
import dev.amritap.purrsist.spi.LlmClient.Turn;
import dev.amritap.purrsist.spi.ToolStatus;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

/** Checks the JSON we send to and read from Gemini, without calling the real API. */
public class GeminiClientTest {

    private static final String RESPONSE = """
            {"candidates":[{"content":{"role":"model","parts":[
               {"text":"thinking out loud","thought":true},
               {"functionCall":{"name":"run_script","args":{"script":"train","args":{"lr":0.01,"seed":1}}},
                "thoughtSignature":"abc123"},
               {"text":"Starting the sweep."}]},
              "finishReason":"STOP"}],
             "usageMetadata":{"totalTokenCount":321}}
            """;

    @Test
    public void parsesFunctionCallsTextAndTokens() throws Exception {
        LlmResponse response = GeminiClient.parseResponse(Json.parse(RESPONSE));
        assertEquals(1, response.toolCalls().size());
        assertEquals("run_script", response.toolCalls().get(0).name());
        assertEquals(0.01, response.toolCalls().get(0).args().path("args").path("lr").asDouble(), 1e-12);
        assertEquals("Starting the sweep.", response.text()); // thought parts are not shown as text
        assertEquals(321, response.tokens());
    }

    @Test
    public void sendsModelTurnBackUnchangedSoSignaturesSurvive() throws Exception {
        LlmResponse response = GeminiClient.parseResponse(Json.parse(RESPONSE));
        ObjectNode schema = Json.object().put("type", "object");
        LlmRequest request = new LlmRequest("system", "find best lr",
                List.of(new Turn(response, List.of(new ToolOutcome("run_script", ToolStatus.FAILED,
                        null, "exit 2: loss NaN")))),
                List.of(new ToolSpec("run_script", "runs scripts", schema)));

        JsonNode body = GeminiClient.buildRequestBody(request);
        JsonNode contents = body.path("contents");
        assertEquals("Goal: find best lr", contents.path(0).path("parts").path(0).path("text").asText());
        assertEquals("model", contents.path(1).path("role").asText());
        assertEquals("abc123", contents.path(1).path("parts").path(1).path("thoughtSignature").asText());

        JsonNode fr = contents.path(2).path("parts").path(0).path("functionResponse");
        assertEquals("run_script", fr.path("name").asText());
        assertEquals("FAILED", fr.path("response").path("status").asText());
        assertEquals("exit 2: loss NaN", fr.path("response").path("reason").asText());
        assertFalse("a failed call has no output, not an empty one", fr.path("response").has("output"));

        assertEquals("run_script",
                body.path("tools").path(0).path("functionDeclarations").path(0).path("name").asText());
        assertEquals("system", body.path("systemInstruction").path("parts").path(0).path("text").asText());
    }
}
