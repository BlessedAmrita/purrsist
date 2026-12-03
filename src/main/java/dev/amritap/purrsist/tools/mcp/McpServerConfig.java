// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.tools.mcp;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * One MCP server from the job file.
 *
 * <pre>
 * tools:
 *   mcp:
 *     servers:
 *       tracker:
 *         command: [python3, tracker_server.py]
 *         tools: [log_experiment, list_experiments]   # allow-list: nothing else is exposed
 *         safeToRepeat: [list_experiments]             # may be called again after a crash
 *         honorsIdempotencyKey: false                  # true: every tool is safe to repeat
 * </pre>
 *
 * Safety decisions come from the job file, not from the server. MCP servers can
 * describe their tools with hints like "readOnlyHint", but the MCP spec says a
 * client must not trust those for safety, and the server could change between a
 * crash and a resume. The job file is snapshotted into the log, so it cannot.
 */
public record McpServerConfig(String name, List<String> command, Set<String> tools,
                              Set<String> safeToRepeat, boolean honorsIdempotencyKey) {

    /** Separates server and tool in the name the LLM sees: "tracker__log_experiment". */
    public static final String SEPARATOR = "__";

    public static McpServerConfig from(String name, JsonNode node) {
        List<String> command = new ArrayList<>();
        node.path("command").forEach(c -> command.add(c.asText()));
        Set<String> tools = new LinkedHashSet<>();
        node.path("tools").forEach(t -> tools.add(t.asText()));
        Set<String> safe = new LinkedHashSet<>();
        node.path("safeToRepeat").forEach(t -> safe.add(t.asText()));
        return new McpServerConfig(name, List.copyOf(command), tools, safe,
                node.path("honorsIdempotencyKey").asBoolean(false));
    }

    public String exposedName(String tool) {
        return name + SEPARATOR + tool;
    }

    public boolean isSafeToRepeat(String tool) {
        return honorsIdempotencyKey || safeToRepeat.contains(tool);
    }
}
