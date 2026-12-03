// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.tools.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.log.JsonlFile;
import dev.amritap.purrsist.internal.runtime.AgentRuntime;
import dev.amritap.purrsist.internal.runtime.Approvals;
import dev.amritap.purrsist.internal.runtime.RunPaths;
import dev.amritap.purrsist.internal.runtime.RunView;
import dev.amritap.purrsist.job.JobException;
import dev.amritap.purrsist.job.JobLoader;
import dev.amritap.purrsist.job.JobSpec;
import dev.amritap.purrsist.llm.LlmFactory;
import dev.amritap.purrsist.spi.ToolContext;
import dev.amritap.purrsist.spi.ToolResult;
import dev.amritap.purrsist.spi.ToolStatus;
import dev.amritap.purrsist.tools.ToolRegistry;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * MCP support, against the example tracker server (a real MCP server over stdio).
 *
 * The runtime tests crash in the middle of an MCP call and check the one thing that
 * matters: a call that may already have happened is never silently repeated.
 */
public class McpTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    static final class SimulatedCrash extends Error {
        private static final long serialVersionUID = 1L;

        SimulatedCrash(String event) {
            super("simulated crash at " + event);
        }
    }

    private static final String JOB = """
            name: mcp-test
            goal: test
            tools:
              run_script:
                scripts:
                  train:
                    command: [python3, toy_train.py]
                    params: {lr: number, seed: integer}
              summarize_results: {}
              publish_report: {outputDir: reports}
              mcp:
                servers:
                  tracker:
                    command: [python3, tracker_server.py, --data, tracker-data%s]
                    tools: [log_experiment, list_experiments]
                    safeToRepeat: [list_experiments]
                    honorsIdempotencyKey: %s
            budgets:
              maxSteps: 10
              maxTokens: 1000
              toolTimeoutSeconds: 30
              maxRetriesPerTool: 1
              retryBackoffMillis: [0]
              approvalPollMillis: 10
            llm:
              provider: scripted
              sweep:
                script: train
                metric: val_acc
                reportTitle: Test sweep
                logTool: tracker__log_experiment
                grid: {lr: [0.001, 0.01, 0.5], seed: [1, 2]}
            """;

    /** 6 training runs come first, so the first MCP call is tool execution number 7. */
    private static final int FIRST_MCP_EXEC = 7;
    /** lr=0.5 fails on purpose, so 4 runs get logged. */
    private static final int LOGGABLE_RUNS = 4;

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

    private Path workspace(boolean keys) throws Exception {
        Path ws = tmp.newFolder().toPath();
        Files.writeString(ws.resolve("job.yaml"), JOB.formatted(keys ? ", --honor-keys" : "", keys));
        Files.copy(Path.of("examples/sweep/toy_train.py"), ws.resolve("toy_train.py"));
        Files.copy(Path.of("examples/mcp-tracker/tracker_server.py"), ws.resolve("tracker_server.py"));
        return ws;
    }

    private static RunPaths start(Path ws, String runId) {
        RunPaths paths = new RunPaths(ws.resolve("runs"), runId);
        AgentRuntime.create(paths, JobLoader.load(ws.resolve("job.yaml")));
        return paths;
    }

    /** Crashes the Nth time {@code event} happens. */
    private static AgentRuntime.Options crashAt(String event, int n) {
        AtomicInteger seen = new AtomicInteger();
        return new AgentRuntime.Options(false, e -> {
            if (e.equals(event) && seen.incrementAndGet() == n) {
                throw new SimulatedCrash(e);
            }
        }, ms -> { });
    }

    private static AgentRuntime.Options noCrash() {
        return new AgentRuntime.Options(false, e -> { }, ms -> { });
    }

    private static void crash(RunPaths paths, AgentRuntime.Options options) throws Exception {
        try {
            AgentRuntime.execute(paths, LlmFactory::create, options);
            fail("expected the simulated crash");
        } catch (SimulatedCrash expected) {
            // the process "died" here
        }
    }

    private static List<JsonNode> tracker(Path ws) {
        return JsonlFile.readAll(ws.resolve("tracker-data/experiments.jsonl"));
    }

    private static long distinctRuns(Path ws) {
        return tracker(ws).stream().map(e -> e.path("params").asText()).distinct().count();
    }

    // ------------------------------------------------------------------ the client

    @Test
    public void listsAndCallsToolsAndPassesTheIdempotencyKey() throws Exception {
        Path ws = workspace(false);
        McpServerConfig config = McpServerConfig.from("tracker", Json.MAPPER.valueToTree(java.util.Map.of(
                "command", List.of("python3", "tracker_server.py", "--data", "tracker-data"),
                "tools", List.of("log_experiment"))));
        try (McpConnection connection = new McpConnection(config, ws, Set.of())) {
            connection.attach(ws.resolve("run"));
            assertEquals(2, connection.tools().size());
            assertEquals("2025-06-18", connection.protocolVersion());

            McpTool log = new McpTool(connection, "log_experiment");
            assertEquals("tracker__log_experiment", log.name());
            assertFalse("not safe to repeat unless the job says so", log.safeToRepeat());
            assertEquals("number", log.argsSchema().path("properties").path("value").path("type").asText());

            ToolContext ctx = new ToolContext("r", "r:1:0", ws.resolve("run"), ws, Duration.ofSeconds(10), () -> false);
            ToolResult ok = log.execute(ctx, Json.object().put("name", "n").put("params", "lr=1")
                    .put("metric", "acc").put("value", 0.5));
            assertEquals(ToolStatus.OK, ok.status());
            assertEquals("Logged as #1", ok.output().path("text").asText());
            assertEquals("r:1:0", tracker(ws).get(0).path("key").asText());

            ToolResult bad = log.execute(ctx, Json.object().put("name", "n"));
            assertEquals("the tool ran and said no: a final failure", ToolStatus.FAILED, bad.status());
            assertFalse(bad.retryable());

            ToolResult unknown = new McpTool(connection, "no_such_tool").execute(ctx, Json.object());
            assertEquals(ToolStatus.FAILED, unknown.status());
            assertTrue(unknown.reason().contains("rejected"));
        }
    }

    @Test
    public void aTimeoutIsNotRetriedBecauseTheCallMayHaveRun() throws Exception {
        Path ws = workspace(false);
        McpServerConfig config = McpServerConfig.from("tracker", Json.MAPPER.valueToTree(java.util.Map.of(
                "command", List.of("python3", "tracker_server.py", "--data", "tracker-data", "--slow", "3"),
                "tools", List.of("log_experiment"))));
        try (McpConnection connection = new McpConnection(config, ws, Set.of())) {
            connection.attach(ws.resolve("run"));
            ToolContext ctx = new ToolContext("r", "r:1:0", ws.resolve("run"), ws, Duration.ofSeconds(1), () -> false);
            ToolResult result = new McpTool(connection, "log_experiment").execute(ctx, Json.object()
                    .put("name", "n").put("params", "p").put("metric", "m").put("value", 1));
            assertEquals(ToolStatus.TIMED_OUT, result.status());
            assertFalse(result.retryable());
            assertTrue(result.reason().contains("may or may not have run"));
        }
    }

    @Test
    public void aServerThatWillNotStartIsARetryableFailure() throws Exception {
        Path ws = workspace(false);
        McpServerConfig config = McpServerConfig.from("ghost", Json.MAPPER.valueToTree(java.util.Map.of(
                "command", List.of("no-such-program-purrsist-test"), "tools", List.of("x"))));
        try (McpConnection connection = new McpConnection(config, ws, Set.of())) {
            connection.attach(ws.resolve("run"));
            ToolContext ctx = new ToolContext("r", "r:1:0", ws.resolve("run"), ws, Duration.ofSeconds(5), () -> false);
            ToolResult result = new McpTool(connection, "x").execute(ctx, Json.object());
            assertEquals(ToolStatus.FAILED, result.status());
            assertTrue("never sent, so trying again is harmless", result.retryable());
        }
    }

    // ------------------------------------------------------------------ the runtime

    @Test
    public void happyPathLogsEveryRunOnce() throws Exception {
        Path ws = workspace(false);
        RunPaths paths = start(ws, "happy");
        assertEquals(AgentRuntime.Outcome.COMPLETED, AgentRuntime.execute(paths, LlmFactory::create, noCrash()));
        assertEquals(LOGGABLE_RUNS, tracker(ws).size());
        assertTrue(Files.readString(ws.resolve("runs/happy/mcp-tracker.log")).isEmpty());
    }

    @Test
    public void crashMidCallAsksBeforeRepeatingAndDenyMeansNoDuplicate() throws Exception {
        Path ws = workspace(false);
        RunPaths paths = start(ws, "deny");
        // The call reached the tracker, then the worker died before logging the result.
        crash(paths, crashAt("TOOL_EXEC", FIRST_MCP_EXEC));
        assertEquals(1, tracker(ws).size());

        assertEquals(AgentRuntime.Outcome.WAITING_APPROVAL, AgentRuntime.execute(paths, LlmFactory::create, noCrash()));
        JsonNode pending = RunView.summary(paths).path("pendingApprovals").get(0);
        assertTrue(pending.path("repeat").asBoolean());
        assertEquals("deny:1:0~repeat1", pending.path("key").asText());

        Approvals.record(paths.approvals(), pending.path("key").asText(), false, "test");
        assertEquals(AgentRuntime.Outcome.COMPLETED, AgentRuntime.execute(paths, LlmFactory::create, noCrash()));
        assertEquals("no entry logged twice", tracker(ws).size(), distinctRuns(ws));
        assertEquals(LOGGABLE_RUNS, tracker(ws).size());
    }

    @Test
    public void approvingTheRepeatRunsItAgain() throws Exception {
        Path ws = workspace(false);
        RunPaths paths = start(ws, "again");
        crash(paths, crashAt("TOOL_EXEC", FIRST_MCP_EXEC));
        assertEquals(AgentRuntime.Outcome.WAITING_APPROVAL, AgentRuntime.execute(paths, LlmFactory::create, noCrash()));
        Approvals.record(paths.approvals(), "again:1:0~repeat1", true, "test");
        assertEquals(AgentRuntime.Outcome.COMPLETED, AgentRuntime.execute(paths, LlmFactory::create, noCrash()));
        // The person chose to repeat a call that had in fact run: that is their call to make.
        assertEquals(LOGGABLE_RUNS + 1, tracker(ws).size());
    }

    @Test
    public void crashBeforeTheCallStartedRunsItWithoutAsking() throws Exception {
        Path ws = workspace(false);
        RunPaths paths = start(ws, "early");
        // Die right after the intent is logged: TOOL_STARTED was never written, so it certainly did not run.
        crash(paths, crashAt("TOOL_INTENT", FIRST_MCP_EXEC));
        assertEquals(AgentRuntime.Outcome.COMPLETED, AgentRuntime.execute(paths, LlmFactory::create, noCrash()));
        assertEquals(LOGGABLE_RUNS, tracker(ws).size());
    }

    @Test
    public void aServerThatHonoursTheKeyIsRepeatedSafelyWithoutAsking() throws Exception {
        Path ws = workspace(true);
        RunPaths paths = start(ws, "keys");
        crash(paths, crashAt("TOOL_EXEC", FIRST_MCP_EXEC));
        assertEquals(AgentRuntime.Outcome.COMPLETED, AgentRuntime.execute(paths, LlmFactory::create, noCrash()));
        assertEquals(LOGGABLE_RUNS, tracker(ws).size());
        assertEquals(tracker(ws).size(), distinctRuns(ws));
    }

    @Test
    public void mcpToolsAreStoppedWhenTheRunEnds() throws Exception {
        Path ws = workspace(false);
        JobSpec job = JobLoader.load(ws.resolve("job.yaml"));
        try (ToolRegistry registry = ToolRegistry.forJob(job).attach(ws.resolve("run"))) {
            assertEquals(5, registry.specs().size());
        }
        // children.jsonl holds the server's PID; nothing alive should match it now.
        for (JsonNode child : JsonlFile.readAll(ws.resolve("run/children.jsonl"))) {
            assertFalse(ProcessHandle.of(child.path("pid").asLong()).map(ProcessHandle::isAlive).orElse(false));
        }
    }

    // ------------------------------------------------------------------ the job file

    @Test
    public void jobFileRulesForMcp() throws Exception {
        Path ws = workspace(false);
        JobSpec job = JobLoader.load(ws.resolve("job.yaml"));
        assertTrue(JobLoader.toolNames(job.tools()).contains("tracker__log_experiment"));

        String bad = """
                name: x
                goal: y
                tools:
                  mcp:
                    servers:
                      Bad_Name:
                        command: python3
                        safeToRepeat: [z]
                approval: [mcp, tracker__nope]
                llm: {provider: gemini, model: m}
                """;
        Files.writeString(ws.resolve("bad.yaml"), bad);
        try {
            JobLoader.load(ws.resolve("bad.yaml"));
            fail("expected problems");
        } catch (JobException e) {
            String m = e.getMessage();
            assertTrue(m, m.contains("lowercase letters"));
            assertTrue(m, m.contains("needs 'command'"));
            assertTrue(m, m.contains("needs 'tools'"));
            assertTrue(m, m.contains("safeToRepeat names 'z'"));
            assertTrue(m, m.contains("name an MCP tool as server__tool"));
            assertTrue(m, m.contains("'tracker__nope'"));
        }
    }
}
