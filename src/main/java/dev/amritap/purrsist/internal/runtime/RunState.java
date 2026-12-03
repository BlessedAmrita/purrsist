// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.log.LogRecord;
import dev.amritap.purrsist.internal.log.RecordType;
import dev.amritap.purrsist.spi.LlmClient.LlmResponse;
import dev.amritap.purrsist.spi.LlmClient.ToolCall;
import dev.amritap.purrsist.spi.LlmClient.ToolOutcome;
import dev.amritap.purrsist.spi.LlmClient.Turn;
import dev.amritap.purrsist.spi.ToolStatus;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A run's state, rebuilt purely from its log records.
 *
 * "fold" means: start empty, apply each record in order, end with the state.
 * It is a pure function: same records in, same state out. No clock, no random
 * numbers, no files, no network. That purity is what makes recovery trustworthy:
 * after a crash we fold the log again and land in exactly the state we were in.
 */
public final class RunState {

    public enum Status { RUNNING, WAITING_APPROVAL, COMPLETED, FAILED, CANCELLED }

    /** One requested tool call and everything that happened to it. */
    public static final class Intent {
        final String key;
        final int step;
        final int index;
        final String tool;
        final JsonNode args;
        boolean approvalRequested;
        Boolean approved; // null = undecided
        int failedAttempts;
        int started;              // TOOL_STARTED records seen
        boolean uncertain;        // started, and the log does not say how it ended
        boolean repeatRequested;  // asked a person whether to run an uncertain call again
        Boolean repeatApproved;   // null = undecided
        String repeatKey;         // the approval key for that question
        ToolStatus resultStatus; // null = no result yet
        JsonNode resultOutput;
        String resultReason;
        boolean reused;

        Intent(String key, int step, int index, String tool, JsonNode args) {
            this.key = key;
            this.step = step;
            this.index = index;
            this.tool = tool;
            this.args = args;
        }

        public String key() { return key; }
        public String tool() { return tool; }
        public JsonNode args() { return args; }
        public boolean approvalRequested() { return approvalRequested; }
        public Boolean approved() { return approved; }
        public int failedAttempts() { return failedAttempts; }
        public int started() { return started; }
        public boolean uncertain() { return uncertain; }
        public boolean repeatRequested() { return repeatRequested; }
        public Boolean repeatApproved() { return repeatApproved; }
        public boolean resolved() { return resultStatus != null; }
        public ToolStatus resultStatus() { return resultStatus; }
        public JsonNode resultOutput() { return resultOutput; }
        public boolean reused() { return reused; }

        public boolean waitingForApproval() {
            return resultStatus == null
                    && ((approvalRequested && approved == null) || (repeatRequested && repeatApproved == null));
        }

        /** True if the open question is "run it again?" rather than the job's own approval. */
        public boolean waitingForRepeat() {
            return resultStatus == null && repeatRequested && repeatApproved == null;
        }

        /** The key a person approves or denies right now. */
        public String pendingApprovalKey() {
            return waitingForRepeat() ? repeatKey : key;
        }

        ToolOutcome outcome() {
            return new ToolOutcome(tool, resultStatus, resultOutput, resultReason);
        }
    }

    /** One round: ask the LLM, then run the tools it asked for. */
    public static final class Step {
        final int number;
        /** An SDK step is one tool call with no LLM round (see docs/LOG_FORMAT.md). */
        final boolean sdk;
        LlmResponse response; // null = requested but no answer recorded yet
        final List<Intent> intents = new ArrayList<>();

        Step(int number, boolean sdk) {
            this.number = number;
            this.sdk = sdk;
        }

        public int number() { return number; }
        public LlmResponse response() { return response; }
        public List<Intent> intents() { return Collections.unmodifiableList(intents); }

        /** The LLM answered (or it is an SDK step) and every tool call has a final result. */
        public boolean finished() {
            if (sdk) {
                return !intents.isEmpty() && intents.stream().allMatch(Intent::resolved);
            }
            return response != null
                    && intents.size() == response.toolCalls().size()
                    && intents.stream().allMatch(Intent::resolved);
        }
    }

    private String runId;
    private ObjectNode started;
    private boolean sdk;
    private ObjectNode jobSnapshot;
    private Path baseDir;
    private final List<Step> steps = new ArrayList<>();
    private Status status = Status.RUNNING;
    private long tokensUsed;
    private int resumes;
    private int llmRequests;
    private int reusedResults;
    private String finalText;
    private String failReason;
    private String cancelReason;
    private int orphansStopped;
    private long lastSeq;

    private RunState() {
    }

    public static RunState fold(List<LogRecord> records) {
        RunState s = new RunState();
        for (LogRecord r : records) {
            s.apply(r);
        }
        if (s.status == Status.RUNNING && s.steps.stream()
                .flatMap(st -> st.intents.stream()).anyMatch(Intent::waitingForApproval)) {
            s.status = Status.WAITING_APPROVAL;
        }
        return s;
    }

    private void apply(LogRecord r) {
        ObjectNode d = r.data();
        lastSeq = r.seq();
        switch (r.type()) {
            case RUN_STARTED -> {
                runId = d.path("runId").asText();
                started = d;
                sdk = "sdk".equals(d.path("source").asText());
                jobSnapshot = (ObjectNode) d.get("job");
                baseDir = Path.of(d.path("baseDir").asText());
            }
            case RUN_RESUMED -> {
                resumes++;
                orphansStopped += d.path("orphansStopped").asInt(0);
            }
            case LLM_REQUESTED -> {
                llmRequests++;
                int number = d.path("step").asInt();
                if (number == steps.size()) {
                    steps.add(new Step(number, false));
                } else if (number != steps.size() - 1) {
                    throw inconsistent("LLM_REQUESTED for unexpected step " + number, r);
                }
            }
            case LLM_RESPONDED -> {
                Step step = step(d.path("step").asInt(), r);
                List<ToolCall> calls = new ArrayList<>();
                d.path("toolCalls").forEach(c -> calls.add(new ToolCall(c.path("name").asText(), c.path("args"))));
                step.response = new LlmResponse(List.copyOf(calls), d.path("text").asText(""),
                        d.get("raw"), d.path("tokens").asLong());
                tokensUsed += step.response.tokens();
            }
            case TOOL_INTENT -> {
                if (sdk && d.path("step").asInt() == steps.size()) {
                    steps.add(new Step(steps.size(), true));
                }
                Step step = step(d.path("step").asInt(), r);
                step.intents.add(new Intent(d.path("key").asText(), step.number,
                        d.path("index").asInt(), d.path("tool").asText(), d.path("args")));
            }
            case TOOL_STARTED -> {
                Intent intent = intent(d, r);
                intent.started++;
                intent.uncertain = true;
                intent.repeatRequested = false;
                intent.repeatApproved = null;
            }
            case APPROVAL_REQUESTED -> {
                Intent intent = intent(d, r);
                if (d.path("repeat").asBoolean(false)) {
                    intent.repeatRequested = true;
                    intent.repeatKey = d.path("approvalKey").asText();
                } else {
                    intent.approvalRequested = true;
                }
            }
            case APPROVAL_GRANTED, APPROVAL_DENIED -> {
                Intent intent = intent(d, r);
                boolean granted = r.type() == RecordType.APPROVAL_GRANTED;
                if (d.path("repeat").asBoolean(false)) {
                    intent.repeatApproved = granted;
                    if (granted) {
                        intent.uncertain = false; // a person accepted the risk of running it again
                    }
                } else {
                    intent.approved = granted;
                }
            }
            case TOOL_ATTEMPT_FAILED -> {
                Intent intent = intent(d, r);
                intent.failedAttempts++;
                intent.uncertain = false;
            }
            case TOOL_RESULT -> {
                Intent intent = intent(d, r);
                intent.resultStatus = ToolStatus.valueOf(d.path("status").asText());
                intent.resultOutput = d.path("output");
                intent.resultReason = d.hasNonNull("reason") ? d.get("reason").asText() : null;
                intent.reused = d.path("reused").asBoolean(false);
                intent.uncertain = false;
                if (intent.reused) {
                    reusedResults++;
                }
            }
            case RUN_COMPLETED -> {
                status = Status.COMPLETED;
                finalText = d.path("text").asText("");
            }
            case RUN_FAILED -> {
                status = Status.FAILED;
                failReason = d.path("reason").asText("");
            }
            case RUN_CANCELLED -> {
                status = Status.CANCELLED;
                cancelReason = d.path("reason").asText("");
            }
        }
    }

    private Step step(int number, LogRecord r) {
        if (number < 0 || number >= steps.size()) {
            throw inconsistent("record refers to unknown step " + number, r);
        }
        return steps.get(number);
    }

    private Intent intent(ObjectNode d, LogRecord r) {
        String key = d.path("key").asText();
        for (Step step : steps) {
            for (Intent intent : step.intents) {
                if (intent.key.equals(key)) {
                    return intent;
                }
            }
        }
        throw inconsistent("record refers to unknown tool call " + key, r);
    }

    /**
     * The checksums were fine but the records do not make sense together. This
     * points to a bug, not a crash, so we stop instead of guessing.
     */
    private static IllegalStateException inconsistent(String message, LogRecord r) {
        return new IllegalStateException("Log is inconsistent at record " + r.seq() + ": " + message);
    }

    /** History to show the LLM: every finished step, with tool outcomes in call order. */
    public List<Turn> history() {
        List<Turn> turns = new ArrayList<>();
        for (Step step : steps) {
            if (!step.finished()) {
                break;
            }
            turns.add(new Turn(step.response, step.intents.stream().map(Intent::outcome).toList()));
        }
        return turns;
    }

    public Step currentStep() {
        return steps.isEmpty() ? null : steps.get(steps.size() - 1);
    }

    public List<Step> steps() { return Collections.unmodifiableList(steps); }
    public String runId() { return runId; }
    public ObjectNode jobSnapshot() { return jobSnapshot; }
    /** The RUN_STARTED data, as written. */
    public ObjectNode started() { return started; }
    /** True for runs written by an SDK (e.g. Python) rather than started from a job.yaml. */
    public boolean sdk() { return sdk; }
    public Path baseDir() { return baseDir; }
    public Status status() { return status; }
    public long tokensUsed() { return tokensUsed; }
    public int resumes() { return resumes; }
    public int llmRequests() { return llmRequests; }
    public int reusedResults() { return reusedResults; }
    public String finalText() { return finalText; }
    public String failReason() { return failReason; }
    public String cancelReason() { return cancelReason; }
    public int orphansStopped() { return orphansStopped; }

    /** True once the run can never change again. */
    public boolean finished() {
        return status == Status.COMPLETED || status == Status.FAILED || status == Status.CANCELLED;
    }
    public long lastSeq() { return lastSeq; }
}
