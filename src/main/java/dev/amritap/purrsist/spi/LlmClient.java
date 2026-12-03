// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.spi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;

import java.util.List;

/**
 * Asks a language model what to do next.
 *
 * Implementations: GeminiClient and OpenAiCompatibleClient (real APIs) and ScriptedSweepLlm (a deterministic
 * stand-in used for demos without an API key and for crash tests, where 500
 * runs against a paid API would be slow, costly and non-repeatable).
 */
public interface LlmClient {

    LlmResponse next(LlmRequest request) throws LlmException;

    /** A tool the model may call. */
    record ToolSpec(String name, String description, JsonNode parametersSchema) {
    }

    /** One requested tool call. */
    record ToolCall(String name, JsonNode args) {
    }

    /**
     * The model's answer.
     *
     * @param toolCalls tools it wants run, in order. Empty means "I'm finished".
     * @param text      any text it wrote. When finished, this is the final summary.
     * @param raw       the provider's exact response content. Stored in the log and
     *                  sent back verbatim in later requests, because some models
     *                  (e.g. Gemini with thinking) require their own output unchanged.
     * @param tokens    tokens used by this call, for the budget
     */
    record LlmResponse(List<ToolCall> toolCalls, String text, JsonNode raw, long tokens) {
    }

    /** The outcome of one tool call, as shown back to the model. */
    record ToolOutcome(String toolName, ToolStatus status, JsonNode output, String reason) {

        /** What every provider shows the model: the status, the output if any, and why it failed if it did. */
        public ObjectNode asJson() {
            ObjectNode json = Json.object();
            json.put("status", status.name());
            if (output != null && !output.isNull() && !output.isMissingNode()) {
                json.set("output", output);
            }
            if (reason != null) {
                json.put("reason", reason);
            }
            return json;
        }
    }

    /** A past exchange: what the model asked for, and what happened. */
    record Turn(LlmResponse modelResponse, List<ToolOutcome> outcomes) {
    }

    record LlmRequest(String systemPrompt, String goal, List<Turn> history, List<ToolSpec> tools) {
    }

    /** The model could not be reached or answered badly. The run stays resumable. */
    class LlmException extends Exception {
        private static final long serialVersionUID = 1L;

        public LlmException(String message) {
            super(message);
        }

        public LlmException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
