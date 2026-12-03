// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.tools;

import com.fasterxml.jackson.databind.JsonNode;
import dev.amritap.purrsist.internal.ChildEnv;
import dev.amritap.purrsist.job.JobSpec;
import dev.amritap.purrsist.spi.LlmClient.ToolSpec;
import dev.amritap.purrsist.spi.Tool;
import dev.amritap.purrsist.tools.mcp.McpConnection;
import dev.amritap.purrsist.tools.mcp.McpServerConfig;
import dev.amritap.purrsist.tools.mcp.McpTool;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The tools a job enabled, built from their config in the job file.
 *
 * Closeable because MCP tools own a server process each; closing the registry
 * stops them. Built-in tools own nothing.
 */
public final class ToolRegistry implements AutoCloseable {

    private final Map<String, Tool> tools = new LinkedHashMap<>();
    private final List<McpConnection> connections;

    public ToolRegistry(List<Tool> tools) {
        this(tools, List.of());
    }

    private ToolRegistry(List<Tool> tools, List<McpConnection> connections) {
        tools.forEach(t -> this.tools.put(t.name(), t));
        this.connections = connections;
    }

    public static ToolRegistry forJob(JobSpec job) {
        List<Tool> list = new ArrayList<>();
        List<McpConnection> connections = new ArrayList<>();
        Set<String> hidden = ChildEnv.secretsOf(job);
        for (Map.Entry<String, JsonNode> entry : job.tools().entrySet()) {
            switch (entry.getKey()) {
                case "run_script" -> list.add(new RunScriptTool(entry.getValue(), hidden));
                case "summarize_results" -> list.add(new SummarizeResultsTool());
                case "publish_report" -> list.add(new PublishReportTool(entry.getValue()));
                case "mcp" -> entry.getValue().path("servers").fields().forEachRemaining(server -> {
                    McpConnection connection = new McpConnection(
                            McpServerConfig.from(server.getKey(), server.getValue()), job.baseDir(), hidden);
                    connections.add(connection);
                    connection.config().tools().forEach(t -> list.add(new McpTool(connection, t)));
                });
                default -> throw new IllegalArgumentException("Unknown tool " + entry.getKey());
            }
        }
        return new ToolRegistry(list, connections);
    }

    /** Tells tools which run they work for (MCP servers keep their logs in its folder). */
    public ToolRegistry attach(Path runDir) {
        connections.forEach(c -> c.attach(runDir));
        return this;
    }

    public Optional<Tool> get(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    public List<ToolSpec> specs() {
        return tools.values().stream()
                .map(t -> new ToolSpec(t.name(), t.description(), t.argsSchema()))
                .toList();
    }

    @Override
    public void close() {
        connections.forEach(McpConnection::close);
    }
}
