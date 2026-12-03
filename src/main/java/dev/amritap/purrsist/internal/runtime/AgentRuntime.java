// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.AtomicFiles;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.log.LogRecord;
import dev.amritap.purrsist.internal.log.RecordType;
import dev.amritap.purrsist.internal.log.RunLock;
import dev.amritap.purrsist.internal.log.StepLog;
import dev.amritap.purrsist.job.JobLoader;
import dev.amritap.purrsist.job.JobSpec;
import dev.amritap.purrsist.spi.LlmClient;
import dev.amritap.purrsist.spi.LlmClient.LlmException;
import dev.amritap.purrsist.spi.LlmClient.LlmRequest;
import dev.amritap.purrsist.spi.LlmClient.LlmResponse;
import dev.amritap.purrsist.spi.LlmClient.ToolCall;
import dev.amritap.purrsist.spi.Tool;
import dev.amritap.purrsist.spi.ToolContext;
import dev.amritap.purrsist.spi.ToolResult;
import dev.amritap.purrsist.tools.ToolRegistry;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * Drives one run forward, one durable step at a time.
 *
 * The loop never keeps important state in memory. Each turn it folds the log
 * into a RunState, decides the single next action, writes it to the log, and
 * goes round again. So "start fresh" and "resume after a crash" are the same
 * code path: whatever the log says is where we are.
 *
 * THE GOLDEN ORDERING RULE for every tool call:
 *   1. log TOOL_INTENT                      (fsynced)
 *   2. if the job requires it: log APPROVAL_REQUESTED, wait for a decision, log it
 *   3. tool.execute(key) - the tool first checks whether this key is already done
 *   4. log TOOL_RESULT                      (fsynced)
 *   5. only now does the LLM see the result
 * The dangerous window is between 3 and 4. The tool ran, but the log does not
 * know. On restart we call the tool again with the same key, and the tool's own
 * "already done?" check stops the work happening twice.
 *
 * Some tools cannot check (most MCP servers have no idempotency key). For those,
 * step 3 starts by logging TOOL_STARTED. If a restart finds TOOL_STARTED with no
 * outcome, nobody can know whether the call happened, so the runtime does not
 * guess: it asks a person "run it again?" (an approval with "repeat": true).
 */
public final class AgentRuntime {

    /** How a call to execute() ended. */
    public enum Outcome { COMPLETED, FAILED, WAITING_APPROVAL, CANCELLED }

    /** Called at named moments so tests can crash the process exactly there. */
    @FunctionalInterface
    public interface CrashHook {
        void at(String event);
    }

    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /**
     * @param waitForApproval true: block until someone approves or denies.
     *                        false: stop with WAITING_APPROVAL and resume later.
     */
    public record Options(boolean waitForApproval, CrashHook crashHook, Sleeper sleeper) {
        public static Options defaults(boolean waitForApproval) {
            return new Options(waitForApproval, CrashPoints.fromEnvironment(), Thread::sleep);
        }
    }

    /** Max characters of tool output kept in the log; bigger outputs are truncated. */
    private static final int MAX_OUTPUT_CHARS = 64_000;

    private static final String SYSTEM_PROMPT = """
            You are an agent running inside Purrsist, a runtime that records every step you take.
            Work towards the goal using only the tools provided. Each tool result tells you its
            status: OK, OK_EMPTY (ran fine but found nothing), FAILED, TIMED_OUT or DENIED (a
            person refused it). Treat these differently and never present a failed step as a
            result. When the goal is met, reply with a short final summary and call no tools.
            """;

    private final RunPaths paths;
    private final Options options;
    private final StepLog log;
    private final JobSpec job;
    private final ToolRegistry tools;
    private final LlmClient llm;

    private AgentRuntime(RunPaths paths, Options options, StepLog log, JobSpec job,
                         ToolRegistry tools, LlmClient llm) {
        this.paths = paths;
        this.options = options;
        this.log = log;
        this.job = job;
        this.tools = tools;
        this.llm = llm;
    }

    /**
     * Creates a new run: writes RUN_STARTED with a snapshot of the job. Does not execute it.
     *
     * Atomic on purpose (found by the crash benchmark): the first record is written to
     * a temporary file which is then renamed into place. A crash during creation leaves
     * either no run at all, or a complete one. It can never leave an empty log, which
     * could be neither resumed nor created again.
     *
     * @return true if the run was created, false if it already existed with the same job
     *         (so "purrsist run --run-id X" can safely be repeated after a crash)
     */
    public static boolean create(RunPaths paths, JobSpec job) {
        if (Files.exists(paths.wal())) {
            List<LogRecord> existing = StepLog.readOnly(paths.wal());
            if (!existing.isEmpty() && job.snapshot().equals(existing.get(0).data().get("job"))) {
                return false;
            }
            throw new IllegalStateException("Run " + paths.runId() + " already exists with a different job");
        }
        Path tmp = paths.wal().resolveSibling("steps.wal.creating");
        try (RunLock ignored = RunLock.acquire(paths.lock(), 2000)) {
            Files.deleteIfExists(tmp);
            try (StepLog newLog = StepLog.openForWrite(tmp)) {
                ObjectNode data = Json.object();
                data.put("runId", paths.runId());
                data.put("baseDir", job.baseDir().toString());
                data.set("job", job.snapshot());
                newLog.append(RecordType.RUN_STARTED, data);
            }
            AtomicFiles.publish(tmp, paths.wal());
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not create run " + paths.runId(), e);
        }
    }

    /**
     * Runs (or resumes) a run until it completes, fails, or waits for approval.
     *
     * @param llmFactory builds the LLM client from the job's own snapshot, so a
     *                   resumed run uses exactly the config it started with
     */
    public static Outcome execute(RunPaths paths, Function<JobSpec, LlmClient> llmFactory, Options options)
            throws InterruptedException {
        return execute(paths, llmFactory, ToolRegistry::forJob, options);
    }

    /** Same as above, with the tools injectable (tests use this to plug in fakes). */
    public static Outcome execute(RunPaths paths, Function<JobSpec, LlmClient> llmFactory,
                                  Function<JobSpec, ToolRegistry> toolFactory, Options options)
            throws InterruptedException {
        if (!Files.exists(paths.wal())) {
            throw new IllegalArgumentException("No run named " + paths.runId() + " in " + paths.runsDir());
        }
        try (RunLock ignored = RunLock.acquire(paths.lock(), 2000);
             StepLog log = StepLog.openForWrite(paths.wal());
             ToolCloser closer = new ToolCloser()) {
            if (log.records().isEmpty()) {
                throw new IllegalStateException("Run " + paths.runId() + " has an empty log, so it never started");
            }
            RunState state = RunState.fold(log.records());
            if (state.finished()) {
                return outcomeOf(state.status());
            }
            if (state.sdk()) {
                // The workflow's code lives in the user's script, not in this log, so only
                // that script can continue the run.
                throw new IllegalStateException("Run " + paths.runId() + " was started by the "
                        + state.started().path("sdk").path("lang").asText("SDK") + " SDK (workflow '"
                        + state.started().path("workflow").asText() + "'). Continue it by running your script again.");
            }
            JobSpec job = JobLoader.fromTree(state.jobSnapshot(), state.baseDir());
            ToolRegistry registry = closer.hold(toolFactory.apply(job).attach(paths.runDir()));
            AgentRuntime runtime = new AgentRuntime(paths, options, log, job, registry, llmFactory.apply(job));
            if (log.records().size() > 1) {
                // We hold the run lock, so any script still alive from an earlier worker is an orphan.
                int orphans = OrphanReaper.reap(paths.children());
                runtime.append(RecordType.RUN_RESUMED, Json.object()
                        .put("afterSeq", state.lastSeq()).put("orphansStopped", orphans));
            }
            return runtime.loop();
        }
    }

    /** Stops MCP servers when the run stops, however it stops. */
    private static final class ToolCloser implements AutoCloseable {
        private ToolRegistry registry;

        ToolRegistry hold(ToolRegistry r) {
            registry = r;
            return r;
        }

        @Override
        public void close() {
            if (registry != null) {
                registry.close();
            }
        }
    }

    private Outcome loop() throws InterruptedException {
        while (true) {
            RunState state = RunState.fold(log.records());
            if (state.finished()) {
                return outcomeOf(state.status());
            }
            // Checked before every step: a person may have asked the run to stop.
            Optional<JsonNode> cancel = Control.cancelRequest(paths.control());
            if (cancel.isPresent()) {
                append(RecordType.RUN_CANCELLED, Json.object()
                        .put("reason", cancel.get().path("reason").asText())
                        .put("by", cancel.get().path("by").asText()));
                continue;
            }
            RunState.Step current = state.currentStep();

            // A) No step yet, or the last step is fully done: finish, or ask the LLM again.
            if (current == null || current.finished()) {
                if (current != null && current.response().toolCalls().isEmpty()) {
                    append(RecordType.RUN_COMPLETED, Json.object().put("text", current.response().text()));
                    continue;
                }
                if (state.steps().size() >= job.budgets().maxSteps()) {
                    fail("Step budget used up (maxSteps=" + job.budgets().maxSteps() + ")");
                    continue;
                }
                if (state.tokensUsed() >= job.budgets().maxTokens()) {
                    fail("Token budget used up (" + state.tokensUsed() + " of " + job.budgets().maxTokens() + ")");
                    continue;
                }
                int next = state.steps().size();
                append(RecordType.LLM_REQUESTED, Json.object().put("step", next));
                askLlm(next, RunState.fold(log.records()));
                continue;
            }

            // B) We asked the LLM but crashed before its answer was logged: ask again.
            if (current.response() == null) {
                askLlm(current.number(), state);
                continue;
            }

            // C) Work through the requested tool calls in order.
            int index = firstUnresolved(current);
            if (index == current.intents().size()) {
                ToolCall call = current.response().toolCalls().get(index);
                ObjectNode data = Json.object();
                data.put("key", state.runId() + ":" + current.number() + ":" + index);
                data.put("step", current.number());
                data.put("index", index);
                data.put("tool", call.name());
                data.set("args", call.args() == null ? Json.object() : call.args());
                append(RecordType.TOOL_INTENT, data);
                continue;
            }
            if (handleIntent(state, current.intents().get(index))) {
                return Outcome.WAITING_APPROVAL;
            }
        }
    }

    private static Outcome outcomeOf(RunState.Status status) {
        return switch (status) {
            case COMPLETED -> Outcome.COMPLETED;
            case FAILED -> Outcome.FAILED;
            case CANCELLED -> Outcome.CANCELLED;
            default -> throw new IllegalArgumentException("Not a final status: " + status);
        };
    }

    private static int firstUnresolved(RunState.Step step) {
        for (int i = 0; i < step.intents().size(); i++) {
            if (!step.intents().get(i).resolved()) {
                return i;
            }
        }
        return step.intents().size();
    }

    /** Moves one tool call forward by one stage. Returns true to pause the run. */
    private boolean handleIntent(RunState state, RunState.Intent intent) throws InterruptedException {
        Optional<Tool> tool = tools.get(intent.tool());
        if (tool.isEmpty()) {
            appendResult(intent, ToolResult.failed("No tool named '" + intent.tool() + "'", false));
            return false;
        }

        if (job.needsApproval(intent.tool())) {
            if (!intent.approvalRequested()) {
                ObjectNode data = Json.object().put("key", intent.key()).put("tool", intent.tool());
                data.set("args", intent.args());
                append(RecordType.APPROVAL_REQUESTED, data);
                return false;
            }
            if (intent.approved() == null) {
                return awaitDecision(intent, intent.key(), false);
            }
            if (!intent.approved()) {
                appendResult(intent, ToolResult.denied("A person denied this action"));
                return false;
            }
        }

        // A crash left it unclear whether this call ran, and the tool cannot tell us.
        if (intent.uncertain() && !tool.get().safeToRepeat()) {
            if (!intent.repeatRequested()) {
                ObjectNode data = Json.object().put("key", intent.key()).put("tool", intent.tool())
                        .put("repeat", true).put("approvalKey", intent.key() + "~repeat" + intent.started());
                data.set("args", intent.args());
                append(RecordType.APPROVAL_REQUESTED, data);
                return false;
            }
            if (intent.repeatApproved() == null) {
                return awaitDecision(intent, intent.pendingApprovalKey(), true);
            }
            // Granted clears "uncertain", so only a denial gets here.
            appendResult(intent, ToolResult.denied(
                    "This call may already have run before a crash; a person chose not to run it again"));
            return false;
        }

        int attempt = intent.failedAttempts() + 1;
        if (!tool.get().safeToRepeat()) {
            append(RecordType.TOOL_STARTED, Json.object().put("key", intent.key()).put("attempt", attempt));
        }
        ToolContext context = new ToolContext(state.runId(), intent.key(), paths.runDir(), job.baseDir(),
                Duration.ofSeconds(job.budgets().toolTimeoutSeconds()),
                () -> Control.cancelRequest(paths.control()).isPresent());
        ToolResult result;
        try {
            result = tool.get().execute(context, intent.args());
        } catch (RuntimeException e) {
            // Not swallowed: it becomes a visible FAILED result with the real reason.
            result = ToolResult.failed("Tool error: " + e, true);
        }
        options.crashHook().at("TOOL_EXEC");

        // Stopped because of a cancel request: do not record it as the tool's result.
        // The loop records RUN_CANCELLED next, and the call stays unresolved in the log.
        if (!result.succeeded() && Control.cancelRequest(paths.control()).isPresent()) {
            return false;
        }

        if (!result.succeeded() && result.retryable() && attempt <= job.budgets().maxRetriesPerTool()) {
            ObjectNode data = Json.object();
            data.put("key", intent.key());
            data.put("attempt", attempt);
            data.put("status", result.status().name());
            data.put("reason", result.reason());
            append(RecordType.TOOL_ATTEMPT_FAILED, data);
            options.sleeper().sleep(job.budgets().backoffFor(attempt));
            return false;
        }
        appendResult(intent, result);
        return false;
    }

    /**
     * Copies a person's decision from approvals.jsonl into the log, or waits for one.
     * Returns true to pause the run (when not waiting in-process).
     */
    private boolean awaitDecision(RunState.Intent intent, String approvalKey, boolean repeat)
            throws InterruptedException {
        Optional<Boolean> decision = Approvals.find(paths.approvals(), approvalKey);
        if (decision.isPresent()) {
            ObjectNode data = Json.object().put("key", intent.key());
            if (repeat) {
                data.put("repeat", true);
            }
            append(decision.get() ? RecordType.APPROVAL_GRANTED : RecordType.APPROVAL_DENIED, data);
            return false;
        }
        if (!options.waitForApproval()) {
            return true;
        }
        options.sleeper().sleep(job.budgets().approvalPollMillis());
        return false;
    }

    private void askLlm(int stepNumber, RunState state) {
        LlmRequest request = new LlmRequest(SYSTEM_PROMPT, job.goal(), state.history(), tools.specs());
        LlmResponse response;
        try {
            response = llm.next(request);
        } catch (LlmException e) {
            // Not a run failure: the run is intact and can be resumed when the API is back.
            throw new IllegalStateException("LLM call failed, run " + paths.runId()
                    + " is paused and can be resumed: " + e.getMessage(), e);
        }
        ObjectNode data = Json.object();
        data.put("step", stepNumber);
        ArrayNode calls = data.putArray("toolCalls");
        for (ToolCall call : response.toolCalls()) {
            ObjectNode c = calls.addObject();
            c.put("name", call.name());
            c.set("args", call.args() == null ? Json.object() : call.args());
        }
        data.put("text", response.text() == null ? "" : response.text());
        data.set("raw", response.raw() == null ? NullNode.getInstance() : response.raw());
        data.put("tokens", response.tokens());
        append(RecordType.LLM_RESPONDED, data);
    }

    private void appendResult(RunState.Intent intent, ToolResult result) {
        ObjectNode data = Json.object();
        data.put("key", intent.key());
        data.put("status", result.status().name());
        data.set("output", limit(result.output()));
        if (result.reason() != null) {
            data.put("reason", result.reason());
        }
        data.put("reused", result.reused());
        append(RecordType.TOOL_RESULT, data);
    }

    private static JsonNode limit(JsonNode output) {
        if (output == null) {
            return NullNode.getInstance();
        }
        String text = Json.compact(output);
        if (text.length() <= MAX_OUTPUT_CHARS) {
            return output;
        }
        ObjectNode truncated = Json.object();
        truncated.put("truncated", true);
        truncated.put("preview", text.substring(0, 2000));
        return truncated;
    }

    private void fail(String reason) {
        append(RecordType.RUN_FAILED, Json.object().put("reason", reason));
    }

    private void append(RecordType type, ObjectNode data) {
        log.append(type, data);
        options.crashHook().at(type.name());
    }
}
