// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import dev.amritap.purrsist.internal.log.JsonlFile;
import dev.amritap.purrsist.internal.log.LogRecord;
import dev.amritap.purrsist.internal.log.RecordType;
import dev.amritap.purrsist.internal.log.StepLog;
import dev.amritap.purrsist.job.JobLoader;
import dev.amritap.purrsist.job.JobSpec;
import dev.amritap.purrsist.llm.LlmFactory;
import dev.amritap.purrsist.spi.LlmClient;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * End-to-end tests of the runtime with the real tools and the toy Python script.
 * The crash tests stop the run at an exact moment, resume it, and check that
 * the final report is identical and nothing happened twice.
 */
public class AgentRuntimeTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** Thrown by the crash hook to stop the runtime mid-step, like a crash would. */
    static final class SimulatedCrash extends Error {
        private static final long serialVersionUID = 1L;

        SimulatedCrash(String event) {
            super("simulated crash at " + event);
        }
    }

    private static final String JOB = """
            name: test-sweep
            goal: test
            tools:
              run_script:
                scripts:
                  train:
                    command: [python3, toy_train.py]
                    params: {lr: number, seed: integer}
              summarize_results: {}
              publish_report: {outputDir: reports}
            approval: [publish_report]
            budgets:
              maxSteps: 10
              maxTokens: 1000
              toolTimeoutSeconds: 60
              maxRetriesPerTool: 1
              retryBackoffMillis: [0]
              approvalPollMillis: 10
            llm:
              provider: scripted
              sweep:
                script: train
                metric: val_acc
                reportTitle: Test sweep
                grid: {lr: [0.001, 0.01, 0.5], seed: [1, 2]}
            """;

    @BeforeClass
    public static void needsPython() throws Exception {
        boolean ok;
        try {
            ok = new ProcessBuilder("python3", "--version").start().waitFor() == 0;
        } catch (java.io.IOException e) {
            ok = false;
        }
        Assume.assumeTrue("python3 is needed for these tests", ok);
    }

    private Path workspace() throws Exception {
        Path ws = tmp.newFolder().toPath();
        Files.writeString(ws.resolve("job.yaml"), JOB);
        Files.copy(Path.of("examples/sweep/toy_train.py"), ws.resolve("toy_train.py"));
        return ws;
    }

    private static RunPaths start(Path ws, String runId) {
        JobSpec job = JobLoader.load(ws.resolve("job.yaml"));
        RunPaths paths = new RunPaths(ws.resolve("runs"), runId);
        AgentRuntime.create(paths, job);
        return paths;
    }

    private static AgentRuntime.Options options(AgentRuntime.CrashHook hook) {
        return new AgentRuntime.Options(true, hook, ms -> { });
    }

    /** Approves the publish step in advance: its key is runId:2:0 (step 2, first call). */
    private static void preApprove(RunPaths paths) {
        Approvals.record(paths.approvals(), paths.runId() + ":2:0", true, "test");
    }

    private static String report(Path ws, String runId) throws Exception {
        return Files.readString(ws.resolve("reports").resolve(runId + ".md"));
    }

    private static long published(Path ws, String runId) {
        return JsonlFile.readAll(ws.resolve("reports/published.jsonl")).stream()
                .filter(e -> runId.equals(e.path("runId").asText())).count();
    }

    private static int executions(RunPaths paths) {
        return JsonlFile.readAll(paths.executions()).size();
    }

    private static long resultFiles(RunPaths paths) throws Exception {
        Path dir = paths.runDir().resolve("results");
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.toString().endsWith(".json")).count();
        }
    }

    @Test
    public void happyPathCompletesAndPublishesOnce() throws Exception {
        Path ws = workspace();
        RunPaths paths = start(ws, "happy");
        preApprove(paths);

        assertEquals(AgentRuntime.Outcome.COMPLETED,
                AgentRuntime.execute(paths, LlmFactory::create, options(e -> { })));

        String report = report(ws, "happy");
        assertTrue(report.contains("| rank | lr | seed | val_acc |"));
        assertTrue("failed runs must be listed, not shown as zero",
                report.contains("lr=0.5, seed=1: FAILED"));
        assertEquals(1, published(ws, "happy"));
        assertEquals(6, executions(paths)); // 4 successes + 2 non-retryable failures, each run once
        assertEquals(4, resultFiles(paths));
    }

    @Test
    public void crashAtEveryDangerousMomentThenResumeGivesIdenticalResult() throws Exception {
        Path ws = workspace();
        RunPaths baseline = start(ws, "baseline");
        preApprove(baseline);
        AgentRuntime.execute(baseline, LlmFactory::create, options(e -> { }));
        String expected = report(ws, "baseline");

        // TOOL_EXEC #1..#6 are training runs, #7 is summarize, #8 is publish.
        List<String> crashPoints = List.of(
                "RUN_STARTED:1", "LLM_REQUESTED:1", "LLM_RESPONDED:1",
                "TOOL_INTENT:1", "TOOL_EXEC:1", "TOOL_RESULT:1",
                "TOOL_EXEC:3", "TOOL_EXEC:7",
                "APPROVAL_REQUESTED:1", "APPROVAL_GRANTED:1",
                "TOOL_EXEC:8", "TOOL_RESULT:8", "LLM_REQUESTED:4");
        int n = 0;
        for (String point : crashPoints) {
            String runId = "crash" + (n++);
            RunPaths paths = start(ws, runId);
            preApprove(paths);
            String[] spec = point.split(":");
            int[] seen = {0};
            AgentRuntime.CrashHook crashOnce = event -> {
                if (event.equals(spec[0]) && ++seen[0] == Integer.parseInt(spec[1])) {
                    throw new SimulatedCrash(point);
                }
            };
            try {
                AgentRuntime.execute(paths, LlmFactory::create, options(crashOnce));
                if (!point.startsWith("RUN_STARTED")) {
                    fail("expected a crash at " + point);
                }
            } catch (SimulatedCrash expectedCrash) {
                // the "process" died here
            }
            assertEquals(point, AgentRuntime.Outcome.COMPLETED,
                    AgentRuntime.execute(paths, LlmFactory::create, options(e -> { })));

            String reportText = report(ws, runId).replace(runId, "baseline");
            assertEquals("report differs after crash at " + point, expected, reportText);
            assertEquals("published twice after crash at " + point, 1, published(ws, runId));
            assertEquals(4, resultFiles(paths));
            int runs = executions(paths);
            assertTrue("too many executions after crash at " + point + ": " + runs, runs >= 6 && runs <= 7);
        }
    }

    @Test
    public void crashAfterToolRanButBeforeResultIsLoggedDoesNotRerunIt() throws Exception {
        Path ws = workspace();
        RunPaths paths = start(ws, "window");
        preApprove(paths);
        try {
            AgentRuntime.execute(paths, LlmFactory::create, options(e -> {
                if (e.equals("TOOL_EXEC")) {
                    throw new SimulatedCrash(e); // training run #1 finished, result not logged
                }
            }));
            fail("expected crash");
        } catch (SimulatedCrash expected) {
            // died in the dangerous window
        }
        AgentRuntime.execute(paths, LlmFactory::create, options(e -> { }));

        assertEquals("the finished training run must be reused, not run again", 6, executions(paths));
        List<LogRecord> records = StepLog.readOnly(paths.wal());
        long reused = records.stream().filter(r -> r.type() == RecordType.TOOL_RESULT)
                .filter(r -> r.data().path("reused").asBoolean()).count();
        assertEquals(1, reused);
    }

    @Test
    public void waitsForApprovalThenFinishesWhenApproved() throws Exception {
        Path ws = workspace();
        RunPaths paths = start(ws, "approve");
        AgentRuntime.Options noWait = new AgentRuntime.Options(false, e -> { }, ms -> { });

        assertEquals(AgentRuntime.Outcome.WAITING_APPROVAL, AgentRuntime.execute(paths, LlmFactory::create, noWait));
        assertEquals(RunState.Status.WAITING_APPROVAL, RunState.fold(StepLog.readOnly(paths.wal())).status());
        assertEquals(0, published(ws, "approve"));

        preApprove(paths);
        assertEquals(AgentRuntime.Outcome.COMPLETED, AgentRuntime.execute(paths, LlmFactory::create, noWait));
        assertEquals(1, published(ws, "approve"));
    }

    @Test
    public void deniedPublishIsNeverPerformed() throws Exception {
        Path ws = workspace();
        RunPaths paths = start(ws, "deny");
        Approvals.record(paths.approvals(), "deny:2:0", false, "test");

        assertEquals(AgentRuntime.Outcome.COMPLETED,
                AgentRuntime.execute(paths, LlmFactory::create, options(e -> { })));
        assertEquals(0, published(ws, "deny"));
        RunState state = RunState.fold(StepLog.readOnly(paths.wal()));
        assertTrue(state.finalText().contains("not published: DENIED"));
    }

    @Test
    public void llmOutageLeavesRunResumableNotFailed() throws Exception {
        Path ws = workspace();
        RunPaths paths = start(ws, "outage");
        preApprove(paths);
        AtomicBoolean down = new AtomicBoolean(true);
        Function<JobSpec, LlmClient> flaky = job -> request -> {
            if (down.get()) {
                throw new LlmClient.LlmException("503 from provider");
            }
            return LlmFactory.create(job).next(request);
        };
        try {
            AgentRuntime.execute(paths, flaky, options(e -> { }));
            fail("expected the outage to surface");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("can be resumed"));
        }
        assertEquals(RunState.Status.RUNNING, RunState.fold(StepLog.readOnly(paths.wal())).status());

        down.set(false);
        assertEquals(AgentRuntime.Outcome.COMPLETED, AgentRuntime.execute(paths, flaky, options(e -> { })));
    }

    @Test
    public void stepBudgetStopsARunawayAgent() throws Exception {
        Path ws = workspace();
        Files.writeString(ws.resolve("job.yaml"), JOB.replace("maxSteps: 10", "maxSteps: 2"));
        RunPaths paths = start(ws, "budget");
        preApprove(paths);
        assertEquals(AgentRuntime.Outcome.FAILED,
                AgentRuntime.execute(paths, LlmFactory::create, options(e -> { })));
        RunState state = RunState.fold(StepLog.readOnly(paths.wal()));
        assertTrue(state.failReason().contains("maxSteps=2"));
    }

    /** Found by the crash benchmark: a kill during `purrsist run` must never leave a stuck run. */
    @Test
    public void killDuringCreateLeavesNothingHalfMade() throws Exception {
        Path ws = workspace();
        RunPaths paths = new RunPaths(ws.resolve("runs"), "half");
        // What a kill mid-creation leaves behind: only the temporary file, never steps.wal.
        Files.createDirectories(paths.runDir());
        Files.writeString(paths.runDir().resolve("steps.wal.creating"), "1234abcd {\"v\":1,\"se");
        assertTrue(!Files.exists(paths.wal()));

        JobSpec job = JobLoader.load(ws.resolve("job.yaml"));
        assertTrue(AgentRuntime.create(paths, job));
        assertEquals(1, StepLog.readOnly(paths.wal()).size());
    }

    @Test
    public void runningTheSameRunIdAgainContinuesInsteadOfFailing() throws Exception {
        Path ws = workspace();
        JobSpec job = JobLoader.load(ws.resolve("job.yaml"));
        RunPaths paths = new RunPaths(ws.resolve("runs"), "again");
        assertTrue(AgentRuntime.create(paths, job));
        assertTrue("same job: continue", !AgentRuntime.create(paths, job));

        Files.writeString(ws.resolve("job.yaml"), JOB.replace("goal: test", "goal: something else"));
        try {
            AgentRuntime.create(paths, JobLoader.load(ws.resolve("job.yaml")));
            fail("a different job under the same id must be refused");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("different job"));
        }
    }

    @Test
    public void runIdCannotEscapeTheRunsFolder() {
        try {
            new RunPaths(Path.of("runs"), "../../etc");
            fail("expected rejection");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("Invalid run id"));
        }
    }

    @Test
    public void resultOutputIsVisibleToLaterSteps() throws Exception {
        Path ws = workspace();
        RunPaths paths = start(ws, "history");
        preApprove(paths);
        AgentRuntime.execute(paths, LlmFactory::create, options(e -> { }));
        RunState state = RunState.fold(StepLog.readOnly(paths.wal()));
        JsonNode summary = state.history().get(1).outcomes().get(0).output();
        assertEquals(4, summary.path("count").asInt());
        assertEquals(0.001, summary.path("best").path("args").path("lr").asDouble(), 1e-9);
    }

    @Test
    public void cancelledRunStopsBeforeItsNextStepAndStaysStopped() throws Exception {
        Path ws = workspace();
        RunPaths paths = start(ws, "cancel");
        Control.requestCancel(paths.control(), "test", "changed my mind");

        assertEquals(AgentRuntime.Outcome.CANCELLED,
                AgentRuntime.execute(paths, LlmFactory::create, options(e -> { })));
        RunState state = RunState.fold(StepLog.readOnly(paths.wal()));
        assertEquals(RunState.Status.CANCELLED, state.status());
        assertEquals("changed my mind", state.cancelReason());
        assertEquals(0, executions(paths));
        // Final: resuming does nothing.
        assertEquals(AgentRuntime.Outcome.CANCELLED,
                AgentRuntime.execute(paths, LlmFactory::create, options(e -> { })));
    }

    @Test
    public void cancelStopsALongRunningScriptPromptly() throws Exception {
        Path ws = workspace();
        Files.writeString(ws.resolve("slow.yaml"), """
                name: slow
                goal: test
                tools:
                  run_script:
                    scripts:
                      sleepy:
                        command: [python3, -c, "import time; time.sleep(60)"]
                        params: {}
                budgets: {maxSteps: 5, maxTokens: 100, toolTimeoutSeconds: 120, maxRetriesPerTool: 0}
                llm: {provider: gemini, model: unused-in-this-test}
                """);
        RunPaths paths = new RunPaths(ws.resolve("runs"), "slow");
        AgentRuntime.create(paths, JobLoader.load(ws.resolve("slow.yaml")));
        Function<JobSpec, LlmClient> oneCall = job -> request -> request.history().isEmpty()
                ? new LlmClient.LlmResponse(List.of(new LlmClient.ToolCall("run_script",
                        dev.amritap.purrsist.internal.Json.object().put("script", "sleepy"))), "", null, 0)
                : new LlmClient.LlmResponse(List.of(), "done", null, 0);

        AgentRuntime.Outcome[] outcome = new AgentRuntime.Outcome[1];
        Thread worker = new Thread(() -> {
            try {
                outcome[0] = AgentRuntime.execute(paths, oneCall, options(e -> { }));
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        worker.start();
        long deadline = System.currentTimeMillis() + 10_000;
        while (JsonlFile.readAll(paths.children()).isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        long pid = JsonlFile.readAll(paths.children()).get(0).path("pid").asLong();
        long asked = System.currentTimeMillis();
        Control.requestCancel(paths.control(), "test", "stop now");
        worker.join(10_000);

        assertEquals(AgentRuntime.Outcome.CANCELLED, outcome[0]);
        assertTrue("cancel should take well under 60 s", System.currentTimeMillis() - asked < 5_000);
        assertTrue("the script must be stopped", ProcessHandle.of(pid).map(p -> !p.isAlive()).orElse(true));
        // The interrupted call is not recorded as a tool result.
        assertEquals(0, StepLog.readOnly(paths.wal()).stream()
                .filter(r -> r.type() == RecordType.TOOL_RESULT).count());
    }

    @Test
    public void permanentFailureIsRememberedSoACrashDoesNotRerunIt() throws Exception {
        Path ws = workspace();
        RunPaths paths = start(ws, "failure");
        preApprove(paths);
        // Execution #5 is lr=0.5 seed=1, which exits 2 ("NaN loss"). Crash right after it.
        try {
            AgentRuntime.execute(paths, LlmFactory::create, options(e -> {
                if (e.equals("TOOL_EXEC") && executions(paths) == 5) {
                    throw new SimulatedCrash(e);
                }
            }));
            fail("expected crash");
        } catch (SimulatedCrash expected) {
            // died before the failure was logged
        }
        AgentRuntime.execute(paths, LlmFactory::create, options(e -> { }));
        assertEquals("the failed run must not be trained again", 6, executions(paths));
        assertTrue(Files.exists(paths.runDir().resolve("results").resolve("failure_0_4.failure")));
    }

    @Test
    public void viewsExposeReportAndResultsForTheDashboard() throws Exception {
        Path ws = workspace();
        RunPaths paths = start(ws, "views");
        preApprove(paths);
        AgentRuntime.execute(paths, LlmFactory::create, options(e -> { }));

        JsonNode report = RunView.report(paths).orElseThrow();
        assertTrue(report.path("markdown").asText().startsWith("# Test sweep"));
        JsonNode results = RunView.results(paths);
        assertEquals("val_acc", results.path("metric").asText());
        assertEquals(4, results.path("rows").size());
        assertEquals(2, results.path("failures").size());
        JsonNode summary = RunView.summary(paths);
        assertEquals("reports/views.md", summary.path("reportFile").asText());
        assertTrue(!summary.path("resumable").asBoolean());
    }
}
