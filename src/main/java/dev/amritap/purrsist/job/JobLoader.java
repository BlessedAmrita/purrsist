// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.job;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.llm.OpenAiCompatibleClient;
import dev.amritap.purrsist.tools.mcp.McpServerConfig;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Reads a job file (YAML or JSON) and checks it thoroughly before anything runs.
 *
 * Why so strict: a typo like "aproval:" would otherwise be silently ignored and
 * a tool you meant to guard would run without asking. Failing loudly at start is
 * far cheaper than discovering it at 3 am. Unknown keys are errors for this reason.
 */
public final class JobLoader {

    public static final Set<String> KNOWN_TOOLS = Set.of("run_script", "summarize_results", "publish_report", "mcp");
    private static final Pattern SERVER_NAME = Pattern.compile("[a-z][a-z0-9-]{0,23}");
    private static final Pattern MCP_TOOL_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,60}");
    private static final Set<String> TOP_LEVEL_KEYS = Set.of("name", "goal", "tools", "approval", "budgets", "llm");
    private static final Set<String> BUDGET_KEYS = Set.of("maxSteps", "maxTokens", "toolTimeoutSeconds",
            "maxRetriesPerTool", "retryBackoffMillis", "approvalPollMillis");
    private static final Set<String> PARAM_TYPES = Set.of("number", "integer", "string", "boolean");

    private JobLoader() {
    }

    public static JobSpec load(Path file) {
        String text;
        try {
            text = Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read job file " + file, e);
        }
        // SafeConstructor: YAML can otherwise build arbitrary Java objects from tags,
        // a known security hole. Plain maps, lists and scalars only.
        Object parsed = new Yaml(new SafeConstructor(new LoaderOptions())).load(text);
        if (!(parsed instanceof Map)) {
            throw new JobException(List.of("Job file must be a mapping of keys to values"));
        }
        JsonNode tree = Json.MAPPER.valueToTree(parsed);
        Path baseDir = file.toAbsolutePath().normalize().getParent();
        return fromTree((ObjectNode) tree, baseDir);
    }

    /** Rebuilds a JobSpec from the snapshot stored in RUN_STARTED. */
    public static JobSpec fromTree(ObjectNode tree, Path baseDir) {
        List<String> problems = new ArrayList<>();

        unknownKeys(tree, TOP_LEVEL_KEYS, "top level", problems);
        String name = requiredText(tree, "name", problems);
        String goal = requiredText(tree, "goal", problems);

        Map<String, JsonNode> tools = new LinkedHashMap<>();
        JsonNode toolsNode = tree.get("tools");
        if (toolsNode == null || !toolsNode.isObject() || toolsNode.isEmpty()) {
            problems.add("'tools' must list at least one tool");
        } else {
            Iterator<Map.Entry<String, JsonNode>> fields = toolsNode.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String tool = entry.getKey();
                JsonNode config = entry.getValue() == null || entry.getValue().isNull()
                        ? Json.object() : entry.getValue();
                if (!KNOWN_TOOLS.contains(tool)) {
                    problems.add("Unknown tool '" + tool + "'. Known tools: " + new TreeSet<>(KNOWN_TOOLS));
                } else if (!config.isObject()) {
                    problems.add("Config for tool '" + tool + "' must be a mapping");
                } else {
                    validateTool(tool, config, problems);
                    tools.put(tool, config);
                }
            }
        }

        Set<String> approval = new LinkedHashSet<>();
        JsonNode approvalNode = tree.get("approval");
        if (approvalNode != null && !approvalNode.isNull()) {
            if (!approvalNode.isArray()) {
                problems.add("'approval' must be a list of tool names");
            } else {
                Set<String> names = toolNames(tools);
                for (JsonNode item : approvalNode) {
                    String tool = item.asText();
                    if (!names.contains(tool)) {
                        problems.add("'approval' names tool '" + tool + "' which is not in 'tools'"
                                + (tool.equals("mcp") ? "; name an MCP tool as server__tool" : ""));
                    }
                    approval.add(tool);
                }
            }
        }

        JobSpec.Budgets budgets = readBudgets(tree.get("budgets"), problems);
        JsonNode llm = tree.get("llm");
        validateLlm(llm, tools, problems);

        if (!problems.isEmpty()) {
            throw new JobException(problems);
        }
        return new JobSpec(name, goal, tools, approval, budgets, llm, tree.deepCopy(), baseDir);
    }

    // ---------------------------------------------------------------- tools

    private static void validateTool(String tool, JsonNode config, List<String> problems) {
        switch (tool) {
            case "run_script" -> {
                unknownKeys(config, Set.of("scripts"), "run_script", problems);
                JsonNode scripts = config.get("scripts");
                if (scripts == null || !scripts.isObject() || scripts.isEmpty()) {
                    problems.add("run_script needs 'scripts': at least one allowed script");
                    return;
                }
                scripts.fields().forEachRemaining(e -> validateScript(e.getKey(), e.getValue(), problems));
            }
            case "summarize_results" -> unknownKeys(config, Set.of(), "summarize_results", problems);
            case "mcp" -> validateMcp(config, problems);
            case "publish_report" -> {
                unknownKeys(config, Set.of("outputDir"), "publish_report", problems);
                if (!config.path("outputDir").isTextual()) {
                    problems.add("publish_report needs 'outputDir'");
                }
            }
            default -> problems.add("Unknown tool '" + tool + "'");
        }
    }

    private static void validateScript(String name, JsonNode script, List<String> problems) {
        String where = "script '" + name + "'";
        if (!name.matches("[A-Za-z0-9_]+")) {
            problems.add(where + ": name may only use letters, digits and _");
        }
        if (!script.isObject()) {
            problems.add(where + " must be a mapping with 'command' and 'params'");
            return;
        }
        unknownKeys(script, Set.of("command", "params"), where, problems);
        JsonNode command = script.get("command");
        if (command == null || !command.isArray() || command.isEmpty()) {
            problems.add(where + ": 'command' must be a non-empty list, e.g. [python3, train.py]");
        }
        JsonNode params = script.get("params");
        if (params == null || !params.isObject()) {
            problems.add(where + ": 'params' must map each parameter to a type");
            return;
        }
        params.fields().forEachRemaining(p -> {
            if (!p.getKey().matches("[A-Za-z][A-Za-z0-9_]*")) {
                problems.add(where + ": invalid parameter name '" + p.getKey() + "'");
            }
            if (!PARAM_TYPES.contains(p.getValue().asText())) {
                problems.add(where + ": parameter '" + p.getKey() + "' has type '"
                        + p.getValue().asText() + "', expected one of " + PARAM_TYPES);
            }
        });
    }

    // ---------------------------------------------------------------- budgets

    private static JobSpec.Budgets readBudgets(JsonNode node, List<String> problems) {
        if (node == null || !node.isObject()) {
            problems.add("'budgets' is required: maxSteps, maxTokens, toolTimeoutSeconds, maxRetriesPerTool");
            return null;
        }
        unknownKeys(node, BUDGET_KEYS, "budgets", problems);
        int maxSteps = positiveInt(node, "maxSteps", problems);
        long maxTokens = positiveLong(node, "maxTokens", problems);
        int timeout = positiveInt(node, "toolTimeoutSeconds", problems);
        int retries = node.path("maxRetriesPerTool").asInt(-1);
        if (!node.has("maxRetriesPerTool") || retries < 0) {
            problems.add("budgets.maxRetriesPerTool must be 0 or more");
        }
        List<Long> backoff = new ArrayList<>();
        JsonNode backoffNode = node.get("retryBackoffMillis");
        if (backoffNode != null) {
            if (!backoffNode.isArray()) {
                problems.add("budgets.retryBackoffMillis must be a list of milliseconds");
            } else {
                backoffNode.forEach(n -> backoff.add(n.asLong()));
            }
        }
        long poll = node.has("approvalPollMillis") ? node.get("approvalPollMillis").asLong() : 1000;
        return new JobSpec.Budgets(maxSteps, maxTokens, timeout, retries, List.copyOf(backoff), poll);
    }

    private static void validateMcp(JsonNode config, List<String> problems) {
        unknownKeys(config, Set.of("servers"), "mcp", problems);
        JsonNode servers = config.get("servers");
        if (servers == null || !servers.isObject() || servers.isEmpty()) {
            problems.add("mcp needs 'servers': at least one MCP server");
            return;
        }
        servers.fields().forEachRemaining(e -> {
            String where = "mcp server '" + e.getKey() + "'";
            JsonNode s = e.getValue();
            if (!SERVER_NAME.matcher(e.getKey()).matches()) {
                problems.add(where + ": names use lowercase letters, digits and '-', starting with a letter");
            }
            if (s == null || !s.isObject()) {
                problems.add(where + " must be a mapping");
                return;
            }
            unknownKeys(s, Set.of("command", "tools", "safeToRepeat", "honorsIdempotencyKey"), where, problems);
            JsonNode command = s.get("command");
            if (command == null || !command.isArray() || command.isEmpty()) {
                problems.add(where + " needs 'command': the program and its arguments, as a list");
            }
            JsonNode tools = s.get("tools");
            Set<String> allowed = new LinkedHashSet<>();
            if (tools == null || !tools.isArray() || tools.isEmpty()) {
                // An allow-list, like run_script's: a server may offer tools you never meant the agent to have.
                problems.add(where + " needs 'tools': the server's tools the agent may use");
            } else {
                tools.forEach(t -> {
                    if (!MCP_TOOL_NAME.matcher(t.asText()).matches()) {
                        problems.add(where + ": '" + t.asText() + "' is not a valid tool name");
                    }
                    allowed.add(t.asText());
                });
            }
            s.path("safeToRepeat").forEach(t -> {
                if (!allowed.contains(t.asText())) {
                    problems.add(where + ": safeToRepeat names '" + t.asText() + "', which is not in its 'tools'");
                }
            });
            if (s.has("honorsIdempotencyKey") && !s.get("honorsIdempotencyKey").isBoolean()) {
                problems.add(where + ": honorsIdempotencyKey must be true or false");
            }
        });
    }

    /** Every tool name the LLM can call: built-in tools, and "server__tool" for MCP tools. */
    public static Set<String> toolNames(Map<String, JsonNode> tools) {
        Set<String> names = new LinkedHashSet<>();
        tools.forEach((tool, config) -> {
            if (!tool.equals("mcp")) {
                names.add(tool);
                return;
            }
            config.path("servers").fields().forEachRemaining(s ->
                    s.getValue().path("tools").forEach(t ->
                            names.add(s.getKey() + McpServerConfig.SEPARATOR + t.asText())));
        });
        return names;
    }

    // ---------------------------------------------------------------- llm

    private static void validateLlm(JsonNode llm, Map<String, JsonNode> tools, List<String> problems) {
        if (llm == null || !llm.isObject()) {
            problems.add("'llm' is required, with 'provider: gemini', 'provider: openai-compatible' or 'provider: scripted'");
            return;
        }
        String provider = llm.path("provider").asText("");
        switch (provider) {
            case "gemini" -> {
                unknownKeys(llm, Set.of("provider", "model", "apiKeyEnv"), "llm", problems);
                if (!llm.path("model").isTextual() || llm.path("model").asText().isBlank()) {
                    problems.add("llm.model is required for gemini (put the model name here, not in code)");
                }
            }
            case "openai-compatible" -> {
                unknownKeys(llm, Set.of("provider", "model", "baseUrl", "apiKeyEnv"), "llm", problems);
                if (!llm.path("model").isTextual() || llm.path("model").asText().isBlank()) {
                    problems.add("llm.model is required for openai-compatible");
                }
                if (llm.has("apiKeyEnv") && (!llm.path("apiKeyEnv").isTextual() || llm.path("apiKeyEnv").asText().isBlank())) {
                    problems.add("llm.apiKeyEnv must name an environment variable (leave it out for servers without keys)");
                }
                try {
                    OpenAiCompatibleClient.endpoint(llm.path("baseUrl").asText(""), llm.has("apiKeyEnv"));
                } catch (IllegalArgumentException e) {
                    problems.add("llm.baseUrl: " + e.getMessage());
                }
            }
            case "scripted" -> {
                unknownKeys(llm, Set.of("provider", "sweep"), "llm", problems);
                JsonNode sweep = llm.get("sweep");
                if (sweep == null || !sweep.isObject()) {
                    problems.add("llm.sweep is required for the scripted provider");
                    return;
                }
                unknownKeys(sweep, Set.of("script", "grid", "metric", "reportTitle", "logTool"), "llm.sweep", problems);
                if (sweep.has("logTool") && !toolNames(tools).contains(sweep.path("logTool").asText())) {
                    problems.add("llm.sweep.logTool '" + sweep.path("logTool").asText()
                            + "' is not a tool in 'tools' (MCP tools are named server__tool)");
                }
                for (String key : List.of("script", "metric", "reportTitle")) {
                    if (!sweep.path(key).isTextual()) {
                        problems.add("llm.sweep." + key + " is required");
                    }
                }
                if (!sweep.path("grid").isObject() || sweep.path("grid").isEmpty()) {
                    problems.add("llm.sweep.grid must map parameter names to lists of values");
                }
                JsonNode scripts = tools.getOrDefault("run_script", Json.object()).path("scripts");
                if (sweep.path("script").isTextual() && !scripts.has(sweep.path("script").asText())) {
                    problems.add("llm.sweep.script '" + sweep.path("script").asText()
                            + "' is not an allowed script in run_script");
                }
                for (String needed : List.of("run_script", "summarize_results", "publish_report")) {
                    if (!tools.containsKey(needed)) {
                        problems.add("The scripted provider needs tool '" + needed + "'");
                    }
                }
            }
            default -> problems.add("llm.provider must be 'gemini', 'openai-compatible' or 'scripted', got '"
                    + provider + "'");
        }
    }

    // ---------------------------------------------------------------- helpers

    private static void unknownKeys(JsonNode node, Set<String> allowed, String where, List<String> problems) {
        node.fieldNames().forEachRemaining(key -> {
            if (!allowed.contains(key)) {
                problems.add("Unknown key '" + key + "' in " + where
                        + (allowed.isEmpty() ? "" : "; allowed: " + new TreeSet<>(allowed)));
            }
        });
    }

    private static String requiredText(JsonNode node, String key, List<String> problems) {
        JsonNode value = node.get(key);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            problems.add("'" + key + "' is required");
            return null;
        }
        return value.asText().strip();
    }

    private static int positiveInt(JsonNode node, String key, List<String> problems) {
        int value = node.path(key).asInt(0);
        if (value <= 0) {
            problems.add("budgets." + key + " must be a positive whole number");
        }
        return value;
    }

    private static long positiveLong(JsonNode node, String key, List<String> problems) {
        long value = node.path(key).asLong(0);
        if (value <= 0) {
            problems.add("budgets." + key + " must be a positive whole number");
        }
        return value;
    }
}
