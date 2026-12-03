// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.Text;
import dev.amritap.purrsist.internal.log.JsonlFile;
import dev.amritap.purrsist.internal.log.LogRecord;
import dev.amritap.purrsist.internal.log.RecordType;
import dev.amritap.purrsist.internal.log.RunLock;
import dev.amritap.purrsist.internal.log.StepLog;
import dev.amritap.purrsist.spi.ToolStatus;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Read-only views of runs for people: the dashboard, `purrsist status` and `purrsist trace`.
 *
 * Everything here only READS the log (StepLog.readOnly), so it is safe to call
 * while a worker is writing. The one exception is approvals, which go through
 * Approvals.record into their own file, never into the log.
 */
public final class RunView {

    private RunView() {
    }

    public static List<String> listRunIds(Path runsDir) {
        if (!Files.isDirectory(runsDir)) {
            return List.of();
        }
        try (Stream<Path> dirs = Files.list(runsDir)) {
            return dirs.filter(d -> Files.exists(d.resolve("steps.wal")))
                    .map(d -> d.getFileName().toString())
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not list " + runsDir, e);
        }
    }

    /** One run's headline numbers. */
    public static ObjectNode summary(RunPaths paths) {
        List<LogRecord> records = StepLog.readOnly(paths.wal());
        RunState state = RunState.fold(records);
        ObjectNode out = Json.object();
        out.put("runId", paths.runId());
        JsonNode job = describedJob(state);
        out.put("source", state.sdk() ? "sdk" : "job");
        out.put("job", job.path("name").asText());
        out.put("goal", job.path("goal").asText());
        ObjectNode budget = out.putObject("budget");
        budget.put("maxSteps", job.path("budgets").path("maxSteps").asInt());
        budget.put("maxTokens", job.path("budgets").path("maxTokens").asLong());
        budget.put("provider", job.path("llm").path("provider").asText());
        out.put("status", state.status().name());
        boolean active = RunLock.isHeld(paths.lock());
        out.put("active", active);
        out.put("startedAt", records.isEmpty() ? 0 : records.get(0).at());
        out.put("updatedAt", records.isEmpty() ? 0 : records.get(records.size() - 1).at());
        out.put("lastSeq", state.lastSeq());
        out.put("steps", state.steps().size());
        out.put("resumes", state.resumes());
        out.put("llmCalls", state.llmRequests());
        out.put("tokens", state.tokensUsed());
        out.put("reusedResults", state.reusedResults());
        out.put("realExecutions", JsonlFile.readAll(paths.executions()).size());
        out.put("orphansStopped", state.orphansStopped());

        int calls = 0;
        int done = 0;
        int failed = 0;
        String reportFile = null;
        ArrayNode pending = out.putArray("pendingApprovals");
        for (RunState.Step step : state.steps()) {
            calls += step.response() == null ? step.intents().size() : step.response().toolCalls().size();
            for (RunState.Intent intent : step.intents()) {
                if (intent.resolved()) {
                    done++;
                    if (intent.tool().equals("publish_report") && intent.resultStatus() == ToolStatus.OK) {
                        reportFile = intent.resultOutput().path("file").asText(null);
                    }
                    if (intent.resultStatus() != ToolStatus.OK && intent.resultStatus() != ToolStatus.OK_EMPTY) {
                        failed++;
                    }
                }
                if (intent.waitingForApproval()) {
                    ObjectNode p = pending.addObject();
                    p.put("key", intent.pendingApprovalKey());
                    p.put("tool", intent.tool());
                    p.set("args", intent.args());
                    if (intent.waitingForRepeat()) {
                        p.put("repeat", true);
                        p.put("question", "The worker stopped while this call was running, and this tool "
                                + "cannot tell whether it finished. Run it again?");
                    }
                    // A person may have decided already; the worker copies it into the log on its next pass.
                    Approvals.find(paths.approvals(), intent.pendingApprovalKey())
                            .ifPresent(approved -> p.put("decided", approved ? "approve" : "deny"));
                }
            }
        }
        out.put("toolCalls", calls);
        out.put("toolCallsDone", done);
        out.put("toolCallsFailed", failed);
        if (state.finalText() != null) {
            out.put("finalText", state.finalText());
        }
        if (state.failReason() != null) {
            out.put("failReason", state.failReason());
        }
        if (state.cancelReason() != null) {
            out.put("cancelReason", state.cancelReason());
        }
        if (reportFile != null) {
            out.put("reportFile", reportFile);
        }
        boolean cancelAsked = !state.finished() && Control.cancelRequest(paths.control()).isPresent();
        out.put("cancelRequested", cancelAsked);
        out.put("interrupted", !active && state.status() == RunState.Status.RUNNING);
        // "resumable" means "the Java worker can continue it". An SDK run continues when
        // its own script is run again, never through `purrsist resume`.
        out.put("resumable", !state.sdk() && !active && !state.finished());
        addDisplayState(out);
        return out;
    }

    /**
     * The fields views show, in the shape of a job snapshot. SDK runs have no job, so
     * their workflow name, inputs and step budget are shown in the same places.
     */
    private static JsonNode describedJob(RunState state) {
        if (!state.sdk()) {
            return state.jobSnapshot() == null ? Json.object() : state.jobSnapshot();
        }
        ObjectNode started = state.started();
        ObjectNode job = Json.object();
        job.put("name", started.path("workflow").asText());
        job.put("goal", Text.shorten(Json.compact(started.path("inputs")), 300));
        job.putObject("budgets").put("maxSteps", started.path("budgets").path("maxSteps").asInt());
        job.putObject("llm").put("provider", "sdk");
        return job;
    }

    /** The published report's Markdown, if the run published one. */
    /**
     * What every view shows, worked out once here so the web page and the terminal
     * cannot disagree: state (the cat's pose), progress, budget used, and weight.
     */
    public static void addDisplayState(ObjectNode run) {
        String state = switch (run.path("status").asText()) {
            case "COMPLETED" -> "completed";
            case "FAILED" -> "failed";
            case "CANCELLED" -> "cancelled";
            case "WAITING_APPROVAL" -> "waiting";
            default -> run.path("interrupted").asBoolean() ? "interrupted" : "running";
        };
        int calls = run.path("toolCalls").asInt();
        int progress = "completed".equals(state) ? 100
                : calls == 0 ? 2 : (int) Math.min(96, 100.0 * run.path("toolCallsDone").asInt() / calls);
        JsonNode b = run.path("budget");
        double steps = b.path("maxSteps").asInt() > 0 ? 100.0 * run.path("steps").asInt() / b.path("maxSteps").asInt() : 0;
        double tokens = b.path("maxTokens").asLong() > 0
                ? 100.0 * run.path("tokens").asLong() / b.path("maxTokens").asLong() : 0;
        int budgetUsed = (int) Math.round(Math.max(0, Math.min(100, Math.max(steps, tokens))));
        run.put("state", state);
        run.put("progress", progress);
        run.put("budgetUsed", budgetUsed);
        // 0 light, 1 normal, 2 heavy: the cat eats its budget.
        run.put("weight", budgetUsed < 34 ? 0 : budgetUsed < 67 ? 1 : 2);
    }

    public static Optional<ObjectNode> report(RunPaths paths) {
        RunState state = RunState.fold(StepLog.readOnly(paths.wal()));
        String file = summary(paths).path("reportFile").asText(null);
        if (file == null || state.baseDir() == null) {
            return Optional.empty();
        }
        Path base = state.baseDir().toAbsolutePath().normalize();
        Path report = base.resolve(file).normalize();
        // The path comes from a log record; never let it point outside the job folder.
        if (!report.startsWith(base) || !Files.isRegularFile(report)) {
            return Optional.empty();
        }
        try {
            ObjectNode out = Json.object();
            out.put("file", file);
            out.put("markdown", Files.readString(report));
            return Optional.of(out);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read report " + report, e);
        }
    }

    /**
     * Every stored script result and permanent failure of a run, for the dashboard chart.
     * The metric is the one the job ranks by if it says so, otherwise the first number found.
     */
    public static ObjectNode results(RunPaths paths) {
        RunState state = RunState.fold(StepLog.readOnly(paths.wal()));
        ObjectNode out = Json.object();
        ArrayNode rows = out.putArray("rows");
        ArrayNode failures = out.putArray("failures");
        Path dir = paths.runDir().resolve("results");
        String metric = state.jobSnapshot() == null ? ""
                : state.jobSnapshot().path("llm").path("sweep").path("metric").asText("");
        if (Files.isDirectory(dir)) {
            try (Stream<Path> files = Files.list(dir)) {
                for (Path f : files.sorted().toList()) {
                    String name = f.getFileName().toString();
                    if (name.endsWith(".json")) {
                        JsonNode envelope = Json.parse(Files.readAllBytes(f));
                        rows.add(envelope);
                        if (metric.isEmpty()) {
                            metric = firstNumericField(envelope.path("output"));
                        }
                    } else if (name.endsWith(".failure")) {
                        failures.add(Json.parse(Files.readAllBytes(f)));
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Could not read results of " + paths.runId(), e);
            }
        }
        out.put("metric", metric);
        return out;
    }

    private static String firstNumericField(JsonNode output) {
        for (Iterator<Map.Entry<String, JsonNode>> it = output.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> field = it.next();
            if (field.getValue().isNumber()) {
                return field.getKey();
            }
        }
        return "";
    }

    /** Log records after a sequence number, trimmed for display, each with a readable line. */
    public static ArrayNode events(RunPaths paths, long afterSeq) {
        ArrayNode out = Json.array();
        List<LogRecord> records = StepLog.readOnly(paths.wal());
        List<String> lines = describeAll(records);
        for (int i = 0; i < records.size(); i++) {
            LogRecord r = records.get(i);
            if (r.seq() <= afterSeq) {
                continue;
            }
            ObjectNode e = out.addObject();
            e.put("seq", r.seq());
            e.put("at", r.at());
            e.put("type", r.type().name());
            e.put("text", lines.get(i));
            if (r.type() == RecordType.TOOL_RESULT) {
                e.put("status", r.data().path("status").asText());
                e.put("reused", r.data().path("reused").asBoolean());
            }
        }
        return out;
    }

    /**
     * One human-readable line per record, for the trace and the dashboard timeline.
     * Results and approvals are described by the call they belong to
     * ("train lr=0.003 seed=1"), not by their internal key.
     */
    public static List<String> describeAll(List<LogRecord> records) {
        Map<String, String> calls = new HashMap<>();
        List<String> lines = new ArrayList<>();
        for (LogRecord r : records) {
            if (r.type() == RecordType.TOOL_INTENT) {
                calls.put(r.data().path("key").asText(), callText(r.data().path("tool").asText(), r.data().path("args")));
            }
            lines.add(describe(r, calls));
        }
        return lines;
    }

    /** A tool call in a few words. */
    static String callText(String tool, JsonNode args) {
        return switch (tool) {
            case "run_script" -> {
                StringBuilder sb = new StringBuilder(args.path("script").asText("script"));
                new TreeSet<String>(fieldNames(args.path("args")))
                        .forEach(k -> sb.append(' ').append(k).append('=').append(Json.plainText(args.path("args").path(k))));
                yield sb.toString();
            }
            case "summarize_results" -> "summarize results by " + args.path("metric").asText("?");
            case "publish_report" -> "publish report \"" + Text.shorten(args.path("title").asText(""), 60) + "\"";
            default -> {
                if (!tool.contains("__")) {
                    yield tool + " " + Text.shorten(Json.compact(args), 100);
                }
                // An MCP tool: "tracker: log_experiment params=lr=0.003, seed=1 value=0.9471"
                StringBuilder sb = new StringBuilder(tool.replaceFirst("__", ": "));
                fieldNames(args).forEach(k -> sb.append(' ').append(k).append('=')
                        .append(Text.shorten(Json.plainText(args.path(k)), 40)));
                yield Text.shorten(sb.toString(), 120);
            }
        };
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static String describe(LogRecord r, Map<String, String> calls) {
        JsonNode d = r.data();
        String call = calls.getOrDefault(d.path("key").asText(), d.path("key").asText());
        return switch (r.type()) {
            case RUN_STARTED -> "sdk".equals(d.path("source").asText())
                    ? "Run started: " + d.path("workflow").asText() + " (" + d.path("sdk").path("lang").asText("sdk") + ")"
                    : "Run started: " + d.path("job").path("name").asText();
            case RUN_RESUMED -> "Worker picked the run up again from the log (" + d.path("afterSeq").asLong() + " records)"
                    + (d.path("orphansStopped").asInt() > 0
                    ? "; stopped " + d.path("orphansStopped").asInt() + " orphaned process(es)" : "");
            case LLM_REQUESTED -> "Asked the model for step " + d.path("step").asInt();
            case LLM_RESPONDED -> {
                int n = d.path("toolCalls").size();
                String text = d.path("text").asText("");
                yield n == 0
                        ? "Model finished: " + Text.shorten(text, 160)
                        : "Model asked for " + n + " tool call" + (n == 1 ? "" : "s") + callNames(d.path("toolCalls"))
                        + (text.isBlank() ? "" : " (\"" + Text.shorten(text, 100) + "\")");
            }
            case TOOL_INTENT -> "About to run: " + call;
            case TOOL_STARTED -> "Calling (not safe to repeat): " + call;
            case APPROVAL_REQUESTED -> d.path("repeat").asBoolean(false)
                    ? "May have run before the crash; asking whether to run again: " + call
                    : "Waiting for approval: " + call;
            case APPROVAL_GRANTED -> (d.path("repeat").asBoolean(false) ? "Approved running again: " : "Approved: ") + call;
            case APPROVAL_DENIED -> (d.path("repeat").asBoolean(false) ? "Chose not to run again: " : "Denied: ") + call;
            case TOOL_ATTEMPT_FAILED -> "Attempt " + d.path("attempt").asInt() + " failed ("
                    + d.path("status").asText() + ") for " + call + ": " + Text.shorten(d.path("reason").asText(), 140)
                    + ", will retry";
            case TOOL_RESULT -> {
                String status = d.path("status").asText();
                String reused = d.path("reused").asBoolean() ? " (reused stored result, not run again)" : "";
                String reason = d.hasNonNull("reason") ? ": " + Text.shorten(d.get("reason").asText(), 140) : "";
                yield status + ": " + call + reused + reason;
            }
            case RUN_COMPLETED -> "Run completed";
            case RUN_FAILED -> "Run failed: " + d.path("reason").asText();
            case RUN_CANCELLED -> "Run cancelled: " + d.path("reason").asText();
        };
    }

    private static String callNames(JsonNode calls) {
        List<String> names = new ArrayList<>();
        calls.forEach(c -> {
            if (!names.contains(c.path("name").asText())) {
                names.add(c.path("name").asText());
            }
        });
        return " (" + String.join(", ", names) + ")";
    }

    public static String formatTime(long millis) {
        return String.format(Locale.ROOT, "%tT", millis);
    }
}
