// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.log.JsonlFile;
import dev.amritap.purrsist.spi.LlmClient;
import dev.amritap.purrsist.spi.ToolStatus;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * A fake "LLM" that plans a parameter sweep the same way every time.
 *
 * Turn 0: run the script once for every combination in the grid.
 * (If the job names a logTool, e.g. an MCP experiment tracker: log every successful run there.)
 * Then: summarise the results.
 * Then: publish a report (listing failed runs separately, never as zeros).
 * Last: finish with a one-line summary.
 *
 * Why it exists: crash tests need hundreds of runs that must behave identically,
 * so their reports can be compared byte for byte. A real LLM is slow, costs
 * money and answers differently each time. This also lets anyone try Purrsist
 * without an API key.
 *
 * It reads the conversation history like a real model would, so the runtime
 * cannot tell the difference. That is the point of the LlmClient interface.
 */
public final class ScriptedSweepLlm implements LlmClient {

    private final String script;
    private final JsonNode grid;
    private final String metric;
    private final String reportTitle;
    private final String logTool; // null = no tracker

    public ScriptedSweepLlm(JsonNode sweep) {
        this.script = sweep.path("script").asText();
        this.grid = sweep.path("grid");
        this.metric = sweep.path("metric").asText();
        this.reportTitle = sweep.path("reportTitle").asText();
        this.logTool = sweep.hasNonNull("logTool") ? sweep.get("logTool").asText() : null;
    }

    @Override
    public LlmResponse next(LlmRequest request) {
        countCallForBenchmarks();
        List<Turn> history = request.history();
        if (history.isEmpty()) {
            return calls(runAllCombinations());
        }
        String last = lastTool(history);
        if (last.equals("run_script") && logTool != null) {
            List<ToolCall> logs = logCalls(history.get(history.size() - 1));
            if (!logs.isEmpty()) {
                return calls(logs);
            }
        }
        if (last.equals("run_script") || last.equals(logTool)) {
            return calls(List.of(new ToolCall("summarize_results", Json.object().put("metric", metric))));
        }
        if (last.equals("summarize_results")) {
            return calls(List.of(new ToolCall("publish_report", report(history))));
        }
        return finish(history);
    }

    private static String lastTool(List<Turn> history) {
        List<ToolCall> calls = history.get(history.size() - 1).modelResponse().toolCalls();
        return calls.isEmpty() ? "" : calls.get(0).name();
    }

    private static Turn turnOf(List<Turn> history, String tool) {
        for (Turn turn : history) {
            List<ToolCall> calls = turn.modelResponse().toolCalls();
            if (!calls.isEmpty() && calls.get(0).name().equals(tool)) {
                return turn;
            }
        }
        throw new IllegalStateException("No " + tool + " step in the history");
    }

    /** One tracker entry per run that produced the metric. */
    private List<ToolCall> logCalls(Turn runs) {
        List<ToolCall> calls = new ArrayList<>();
        for (int i = 0; i < runs.outcomes().size(); i++) {
            ToolOutcome outcome = runs.outcomes().get(i);
            JsonNode value = outcome.output() == null ? null : outcome.output().path("output").get(metric);
            if (outcome.status() != ToolStatus.OK || value == null || !value.isNumber()) {
                continue;
            }
            ObjectNode args = Json.object();
            args.put("name", reportTitle);
            args.put("params", describe(runs.modelResponse().toolCalls().get(i).args().path("args")));
            args.put("metric", metric);
            args.put("value", value.asDouble());
            calls.add(new ToolCall(logTool, args));
        }
        return calls;
    }

    private List<ToolCall> runAllCombinations() {
        List<ObjectNode> combos = new ArrayList<>();
        combos.add(Json.object());
        for (Iterator<Map.Entry<String, JsonNode>> it = grid.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> param = it.next();
            List<ObjectNode> next = new ArrayList<>();
            for (ObjectNode combo : combos) {
                for (JsonNode value : param.getValue()) {
                    ObjectNode copy = combo.deepCopy();
                    copy.set(param.getKey(), value);
                    next.add(copy);
                }
            }
            combos = next;
        }
        List<ToolCall> calls = new ArrayList<>();
        for (ObjectNode combo : combos) {
            ObjectNode args = Json.object();
            args.put("script", script);
            args.set("args", combo);
            calls.add(new ToolCall("run_script", args));
        }
        return calls;
    }

    private JsonNode report(List<Turn> history) {
        ToolOutcome summary = turnOf(history, "summarize_results").outcomes().get(0);
        Turn runs = turnOf(history, "run_script");
        StringBuilder md = new StringBuilder();
        JsonNode rows = summary.output() == null ? Json.array() : summary.output().path("rows");

        TreeSet<String> columns = new TreeSet<>();
        rows.forEach(r -> r.path("args").fieldNames().forEachRemaining(columns::add));

        md.append("Ran ").append(runs.outcomes().size()).append(" configurations of `")
                .append(script).append("`, ranked by `").append(metric).append("`.\n\n");
        if (rows.isEmpty()) {
            md.append("No run produced a value for `").append(metric).append("`.\n");
        } else {
            md.append("| rank | ").append(String.join(" | ", columns)).append(" | ").append(metric).append(" |\n");
            md.append("|---:|").append("---|".repeat(columns.size())).append("---:|\n");
            int rank = 1;
            for (JsonNode row : rows) {
                md.append("| ").append(rank++).append(" | ");
                for (String column : columns) {
                    md.append(Json.plainText(row.path("args").path(column))).append(" | ");
                }
                md.append(format(row.path("value").asDouble())).append(" |\n");
            }
            JsonNode best = rows.get(0);
            md.append("\n**Best:** ").append(describe(best.path("args"))).append(" with ")
                    .append(metric).append(" = ").append(format(best.path("value").asDouble())).append("\n");
        }

        List<String> failures = new ArrayList<>();
        for (int i = 0; i < runs.outcomes().size(); i++) {
            ToolOutcome outcome = runs.outcomes().get(i);
            if (outcome.status() != ToolStatus.OK && outcome.status() != ToolStatus.OK_EMPTY) {
                failures.add("- " + describe(runs.modelResponse().toolCalls().get(i).args().path("args"))
                        + ": " + outcome.status() + " (" + outcome.reason() + ")");
            }
        }
        if (!failures.isEmpty()) {
            md.append("\n**Runs with no result** (failed, so not counted as zero):\n");
            failures.forEach(f -> md.append(f).append("\n"));
        }

        ObjectNode args = Json.object();
        args.put("title", reportTitle);
        args.put("markdown", md.toString());
        return args;
    }

    private LlmResponse finish(List<Turn> history) {
        ToolOutcome publish = turnOf(history, "publish_report").outcomes().get(0);
        String text = publish.status() == ToolStatus.OK
                ? "Sweep finished and report published: " + publish.output().path("file").asText()
                : "Sweep finished but the report was not published: " + publish.status();
        return new LlmResponse(List.of(), text, null, 0);
    }

    private static LlmResponse calls(List<ToolCall> calls) {
        return new LlmResponse(calls, "", null, 0);
    }

    private static String describe(JsonNode args) {
        List<String> parts = new ArrayList<>();
        new TreeSet<String>(iterable(args.fieldNames()))
                .forEach(k -> parts.add(k + "=" + Json.plainText(args.path(k))));
        return String.join(", ", parts);
    }

    private static <T> List<T> iterable(Iterator<T> it) {
        List<T> list = new ArrayList<>();
        it.forEachRemaining(list::add);
        return list;
    }

    private static String format(double value) {
        return String.format(Locale.ROOT, "%.4f", value);
    }

    /** The crash benchmark counts LLM calls across process restarts through this file. */
    private static void countCallForBenchmarks() {
        String counter = System.getenv("PURRSIST_BENCH_LLM_COUNTER");
        if (counter != null && !counter.isBlank()) {
            JsonlFile.append(Path.of(counter), Json.object().put("call", 1));
        }
    }
}
