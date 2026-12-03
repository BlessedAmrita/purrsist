// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.tools.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.spi.Tool;
import dev.amritap.purrsist.spi.ToolContext;
import dev.amritap.purrsist.spi.ToolResult;
import dev.amritap.purrsist.spi.ToolStatus;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * One tool of an MCP server, made to look like any other Purrsist tool.
 *
 * The LLM sees it as "server__tool" (for example "tracker__log_experiment"), with
 * the description and argument schema the server reported.
 *
 * The hard part is not calling it, it is deciding what to do when a call may or may
 * not have happened. Purrsist's own tools check their idempotency key before acting,
 * so they are always safe to call again. An MCP tool usually is not: MCP has no
 * standard idempotency key. So:
 *  - failures where the request was never sent, or was rejected, are certain: retry
 *    them (or report them) freely;
 *  - timeouts and lost connections after sending are uncertain: retried only if the
 *    job file says this tool is safe to repeat, otherwise reported, never repeated;
 *  - a crash during the call is handled by the runtime (see TOOL_STARTED).
 */
public final class McpTool implements Tool {

    /** Max characters of text content kept from one result. */
    private static final int MAX_TEXT = 8_000;
    /** JSON Schema keywords Gemini accepts in function parameters. Others are dropped. */
    private static final Set<String> SCHEMA_KEYS = Set.of("type", "description", "properties", "required",
            "items", "enum", "format", "nullable", "minimum", "maximum", "minItems", "maxItems");

    private final McpConnection connection;
    private final String tool;

    public McpTool(McpConnection connection, String tool) {
        this.connection = connection;
        this.tool = tool;
    }

    @Override
    public String name() {
        return connection.config().exposedName(tool);
    }

    @Override
    public String description() {
        return definition().path("description").asText("MCP tool " + tool);
    }

    @Override
    public JsonNode argsSchema() {
        JsonNode schema = definition().path("inputSchema");
        JsonNode clean = schema.isObject() ? simplify(schema) : Json.object();
        if (!clean.has("type")) {
            ((ObjectNode) clean).put("type", "object");
        }
        return clean;
    }

    @Override
    public boolean safeToRepeat() {
        return connection.config().isSafeToRepeat(tool);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) throws InterruptedException {
        JsonNode result;
        try {
            result = connection.callTool(tool, args, ctx.idempotencyKey(), ctx.timeout(), ctx.cancelRequested());
        } catch (McpException e) {
            return failure(e);
        }
        String text = textOf(result.path("content"));
        if (result.path("isError").asBoolean(false)) {
            // The tool ran and reported an error (MCP's "tool execution error"). Retrying won't change it.
            return ToolResult.failed(text.isBlank() ? "The MCP tool reported an error" : text, false);
        }
        ObjectNode output = Json.object();
        output.put("text", text);
        if (result.has("structuredContent")) {
            output.set("structured", result.get("structuredContent"));
        }
        return text.isBlank() && !result.has("structuredContent")
                ? ToolResult.okEmpty(output, "The MCP tool returned no content")
                : ToolResult.ok(output);
    }

    private ToolResult failure(McpException e) {
        if (!e.kind().mayHaveRun()) {
            // Certain it did not run: retrying is harmless unless the server rejected the call.
            return ToolResult.failed(e.getMessage(), e.kind() == McpException.Kind.NOT_SENT);
        }
        boolean retry = safeToRepeat();
        String reason = retry ? e.getMessage()
                : e.getMessage() + ". It may or may not have run on the server, so Purrsist did not repeat it.";
        ToolStatus status = e.kind() == McpException.Kind.TIMED_OUT ? ToolStatus.TIMED_OUT : ToolStatus.FAILED;
        return new ToolResult(status, NullNode.getInstance(), reason, retry, false);
    }

    /** The server's definition of this tool. Starts the server if needed. */
    private JsonNode definition() {
        try {
            for (JsonNode t : connection.tools()) {
                if (tool.equals(t.path("name").asText())) {
                    return t;
                }
            }
        } catch (McpException e) {
            throw new IllegalStateException(e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while listing MCP tools", e);
        }
        throw new IllegalStateException("MCP server '" + connection.config().name()
                + "' does not offer a tool named '" + tool + "'");
    }

    private static String textOf(JsonNode content) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode item : content) {
            if ("text".equals(item.path("type").asText())) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(item.path("text").asText());
            } else {
                // Images, audio and resources are not passed to the model; say they existed.
                sb.append(sb.isEmpty() ? "" : "\n").append("[").append(item.path("type").asText("?"))
                        .append(" content omitted]");
            }
        }
        return sb.length() > MAX_TEXT ? sb.substring(0, MAX_TEXT) + " [truncated]" : sb.toString();
    }

    /** Keeps the parts of a JSON Schema that every LLM API understands. */
    private static JsonNode simplify(JsonNode schema) {
        ObjectNode out = Json.object();
        for (Iterator<Map.Entry<String, JsonNode>> it = schema.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            if (!SCHEMA_KEYS.contains(e.getKey())) {
                continue;
            }
            switch (e.getKey()) {
                case "properties" -> {
                    ObjectNode props = out.putObject("properties");
                    e.getValue().fields().forEachRemaining(p -> props.set(p.getKey(), simplify(p.getValue())));
                }
                case "items" -> out.set("items", simplify(e.getValue()));
                case "type" -> {
                    // ["string", "null"] style unions become the first non-null type.
                    JsonNode type = e.getValue();
                    if (type.isArray()) {
                        for (JsonNode t : type) {
                            if (!"null".equals(t.asText())) {
                                out.put("type", t.asText());
                                break;
                            }
                        }
                    } else {
                        out.set("type", type);
                    }
                }
                default -> out.set(e.getKey(), e.getValue());
            }
        }
        return out;
    }
}
