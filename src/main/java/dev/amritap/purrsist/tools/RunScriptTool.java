// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.AtomicFiles;
import dev.amritap.purrsist.internal.ChildEnv;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.log.JsonlFile;
import dev.amritap.purrsist.internal.runtime.OrphanReaper;
import dev.amritap.purrsist.spi.Tool;
import dev.amritap.purrsist.spi.ToolContext;
import dev.amritap.purrsist.spi.ToolResult;
import dev.amritap.purrsist.spi.ToolStatus;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Runs one of the scripts allowed in the job file, e.g. a training run.
 *
 * Safety: the agent can only pick a script NAME from the allow-list and fill in
 * declared, typed parameters. It can never pass its own command or extra flags.
 * A "run any shell command" tool is the classic way agents cause damage.
 *
 * Script contract (keeps your Python simple):
 *  - accept each parameter as --name value, plus --out PATH
 *  - write a JSON object to PATH, then exit 0
 *  - include "empty": true in the JSON if it ran fine but produced nothing useful
 *  - exit 2 to say "this failed and retrying won't help" (e.g. loss became NaN)
 *  - any other non-zero exit is treated as a crash that may be retried
 *
 * Idempotency: the finished result is stored at results/KEY.json. If that file
 * exists, the script already ran before a crash, so we return the stored result
 * instead of training again. This check is what makes retries after a crash safe.
 */
public final class RunScriptTool implements Tool {

    private record Script(List<String> command, Map<String, String> params) {
    }

    private final Map<String, Script> scripts = new LinkedHashMap<>();
    private final Set<String> hiddenEnv;

    /** @param hiddenEnv environment variables the scripts must not see (Purrsist's LLM key) */
    public RunScriptTool(JsonNode config, Set<String> hiddenEnv) {
        this.hiddenEnv = Set.copyOf(hiddenEnv);
        config.path("scripts").fields().forEachRemaining(entry -> {
            List<String> command = new ArrayList<>();
            entry.getValue().path("command").forEach(part -> command.add(part.asText()));
            Map<String, String> params = new LinkedHashMap<>();
            entry.getValue().path("params").fields()
                    .forEachRemaining(p -> params.put(p.getKey(), p.getValue().asText()));
            scripts.put(entry.getKey(), new Script(List.copyOf(command), params));
        });
    }

    @Override
    public String name() {
        return "run_script";
    }

    @Override
    public String description() {
        return "Runs one allowed script with the given parameters and returns its JSON output. "
                + "Allowed scripts and their parameters: " + describeScripts();
    }

    @Override
    public JsonNode argsSchema() {
        ObjectNode schema = Json.object();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        ObjectNode script = properties.putObject("script");
        script.put("type", "string");
        script.put("description", "Name of the script to run");
        ArrayNode names = script.putArray("enum");
        scripts.keySet().forEach(names::add);

        Map<String, String> allParams = new TreeMap<>();
        scripts.values().forEach(s -> allParams.putAll(s.params()));
        ArrayNode required = schema.putArray("required");
        required.add("script");
        if (!allParams.isEmpty()) {
            ObjectNode args = properties.putObject("args");
            args.put("type", "object");
            args.put("description", "Parameters for the script");
            ObjectNode argProps = args.putObject("properties");
            allParams.forEach((name, type) -> argProps.putObject(name).put("type", type));
            required.add("args");
        }
        return schema;
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) throws InterruptedException {
        String scriptName = args.path("script").asText("");
        Script script = scripts.get(scriptName);
        if (script == null) {
            return ToolResult.failed("Unknown script '" + scriptName + "'. Allowed: " + scripts.keySet(), false);
        }
        JsonNode scriptArgs = args.path("args").isObject() ? args.get("args") : Json.object();
        String argProblem = validateArgs(script, scriptArgs);
        if (argProblem != null) {
            return ToolResult.failed(argProblem, false);
        }

        Path resultsDir = ctx.runDir().resolve("results");
        Path resultFile = resultsDir.resolve(ctx.fileSafeKey() + ".json");

        // 1. Already done before a crash? Return the stored result, do not run again.
        //    That includes permanent failures: a run that diverged will diverge again,
        //    so after a crash it is reported as failed without spending hours on it.
        if (Files.exists(resultFile)) {
            return readStoredResult(resultFile).asReused();
        }
        Path failureFile = resultsDir.resolve(ctx.fileSafeKey() + ".failure");
        if (Files.exists(failureFile)) {
            return readStoredFailure(failureFile).asReused();
        }

        // 2. Record that we are about to really run it (the crash tester counts these).
        ObjectNode execution = Json.object();
        execution.put("key", ctx.idempotencyKey());
        execution.put("script", scriptName);
        JsonlFile.append(ctx.runDir().resolve("executions.jsonl"), execution);

        // 3. Run it, writing to a temporary output file unique to THIS attempt.
        // If a previous worker was killed but its script kept running (an orphan),
        // the orphan writes to its own file. Only the file this process asked for
        // is ever renamed into place, so an orphan can never publish a result.
        Path outFile = resultsDir.resolve(ctx.fileSafeKey() + "." + UUID.randomUUID() + ".out");
        Path logFile = ctx.runDir().resolve("logs").resolve(ctx.fileSafeKey() + ".log");
        try {
            Files.createDirectories(resultsDir);
            Files.createDirectories(logFile.getParent());
            Files.deleteIfExists(outFile);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not prepare folders for " + ctx.idempotencyKey(), e);
        }

        List<String> command = new ArrayList<>(script.command());
        for (Iterator<Map.Entry<String, JsonNode>> it = sorted(scriptArgs); it.hasNext(); ) {
            Map.Entry<String, JsonNode> arg = it.next();
            command.add("--" + arg.getKey());
            // An LLM may send 1.0 for an integer; Python's int("1.0") would fail.
            command.add("integer".equals(script.params().get(arg.getKey()))
                    ? String.valueOf(arg.getValue().asLong())
                    : Json.plainText(arg.getValue()));
        }
        command.add("--out");
        command.add(outFile.toAbsolutePath().toString());

        ProcessBuilder builder = ChildEnv.forTool(new ProcessBuilder(command), hiddenEnv)
                .directory(ctx.baseDir().toFile())
                .redirectErrorStream(true)
                // If nobody reads a child's output, its pipe buffer fills and
                // the child hangs forever. Sending it straight to a file avoids that.
                .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));

        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            return ToolResult.failed("Could not start " + script.command() + ": " + e.getMessage(), false);
        }
        // Remember its PID: if this worker is killed, the next one stops the orphan.
        OrphanReaper.record(ctx.runDir().resolve("children.jsonl"), ctx.idempotencyKey(), process.toHandle());

        // Wait in short slices so a cancel request stops a long training run promptly.
        long deadline = System.currentTimeMillis() + ctx.timeout().toMillis();
        try {
            while (!process.waitFor(Math.max(1, Math.min(250, deadline - System.currentTimeMillis())),
                    TimeUnit.MILLISECONDS)) {
                if (ctx.cancelRequested().getAsBoolean()) {
                    OrphanReaper.stopTree(process.toHandle());
                    return ToolResult.failed("Cancelled by a person while running", false);
                }
                if (System.currentTimeMillis() >= deadline) {
                    OrphanReaper.stopTree(process.toHandle());
                    return ToolResult.timedOut("No result after " + ctx.timeout().toSeconds() + "s");
                }
            }
        } catch (InterruptedException e) {
            OrphanReaper.stopTree(process.toHandle());
            throw e;
        }

        int exit = process.exitValue();
        if (exit == 2) {
            return rememberFailure(failureFile, ctx, scriptName, scriptArgs,
                    "Script reported failure: " + lastLine(logFile));
        }
        if (exit != 0) {
            return ToolResult.failed("Exit code " + exit + ": " + lastLine(logFile), true);
        }
        if (!Files.exists(outFile)) {
            return rememberFailure(failureFile, ctx, scriptName, scriptArgs,
                    "Script exited 0 but did not write its --out file");
        }

        JsonNode output;
        try {
            output = Json.parse(Files.readAllBytes(outFile));
        } catch (IOException | IllegalArgumentException e) {
            return rememberFailure(failureFile, ctx, scriptName, scriptArgs,
                    "Script wrote invalid JSON to --out: " + e.getMessage());
        }
        ToolStatus status = output.path("empty").asBoolean(false) ? ToolStatus.OK_EMPTY : ToolStatus.OK;

        // 4. Store the finished result atomically under the idempotency key.
        ObjectNode envelope = Json.object();
        envelope.put("key", ctx.idempotencyKey());
        envelope.put("script", scriptName);
        envelope.set("args", scriptArgs);
        envelope.put("status", status.name());
        envelope.set("output", output);
        AtomicFiles.write(resultFile, Json.pretty(envelope).getBytes(StandardCharsets.UTF_8));
        try {
            Files.deleteIfExists(outFile);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not remove " + outFile, e);
        }
        return toResult(envelope);
    }

    /**
     * Stores a permanent failure under the idempotency key, so a crash-and-resume
     * reports it again instead of re-running a script that will fail the same way.
     * Retryable failures (crashes, timeouts) are deliberately NOT stored.
     */
    private static ToolResult rememberFailure(Path failureFile, ToolContext ctx, String script,
                                              JsonNode args, String reason) {
        ObjectNode envelope = Json.object();
        envelope.put("key", ctx.idempotencyKey());
        envelope.put("script", script);
        envelope.set("args", args);
        envelope.put("status", "FAILED");
        envelope.put("reason", reason);
        AtomicFiles.write(failureFile, Json.pretty(envelope).getBytes(StandardCharsets.UTF_8));
        return ToolResult.failed(reason, false);
    }

    private static ToolResult readStoredFailure(Path failureFile) {
        try {
            return ToolResult.failed(Json.parse(Files.readAllBytes(failureFile)).path("reason").asText(), false);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read stored failure " + failureFile, e);
        }
    }

    private static ToolResult readStoredResult(Path resultFile) {
        try {
            return toResult(Json.parse(Files.readAllBytes(resultFile)));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read stored result " + resultFile, e);
        }
    }

    private static ToolResult toResult(JsonNode envelope) {
        ObjectNode shown = Json.object();
        shown.set("args", envelope.get("args"));
        shown.set("output", envelope.get("output"));
        return "OK_EMPTY".equals(envelope.path("status").asText())
                ? ToolResult.okEmpty(shown, "Script ran but reported no useful output")
                : ToolResult.ok(shown);
    }

    private static String validateArgs(Script script, JsonNode args) {
        for (Iterator<String> it = args.fieldNames(); it.hasNext(); ) {
            String name = it.next();
            String type = script.params().get(name);
            if (type == null) {
                return "Unknown parameter '" + name + "'. Allowed: " + script.params().keySet();
            }
            JsonNode value = args.get(name);
            boolean ok = switch (type) {
                case "number" -> value.isNumber();
                case "integer" -> value.isIntegralNumber()
                        || (value.isNumber() && value.asDouble() == Math.rint(value.asDouble()));
                case "boolean" -> value.isBoolean();
                default -> value.isTextual() && !value.asText().startsWith("-");
            };
            if (!ok) {
                return "Parameter '" + name + "' must be a " + type + ", got " + value;
            }
        }
        for (String name : script.params().keySet()) {
            if (!args.has(name)) {
                return "Missing parameter '" + name + "'";
            }
        }
        return null;
    }

    /** Sorted so the same args always produce the same command line. */
    private static Iterator<Map.Entry<String, JsonNode>> sorted(JsonNode args) {
        Map<String, JsonNode> map = new TreeMap<>();
        args.fields().forEachRemaining(e -> map.put(e.getKey(), e.getValue()));
        return map.entrySet().iterator();
    }

    private static String lastLine(Path logFile) {
        try {
            if (!Files.exists(logFile)) {
                return "(no output)";
            }
            List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            for (int i = lines.size() - 1; i >= 0; i--) {
                if (!lines.get(i).isBlank()) {
                    String line = lines.get(i).strip();
                    return line.length() > 300 ? line.substring(0, 300) + "..." : line;
                }
            }
            return "(no output)";
        } catch (IOException e) {
            return "(could not read log: " + e.getMessage() + ")";
        }
    }

    private String describeScripts() {
        StringBuilder sb = new StringBuilder();
        scripts.forEach((name, s) -> sb.append(name).append(s.params()).append("; "));
        return sb.toString().strip();
    }
}
