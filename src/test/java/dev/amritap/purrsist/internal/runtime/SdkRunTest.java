// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.log.RecordType;
import dev.amritap.purrsist.internal.log.StepLog;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** Runs written by an SDK (docs/LOG_FORMAT.md, "SDK runs") must read correctly here. */
public class SdkRunTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private RunPaths writeSdkRun() {
        RunPaths paths = new RunPaths(tmp.getRoot().toPath(), "run-sdk-1");
        try (StepLog log = StepLog.openForWrite(paths.wal())) {
            ObjectNode started = Json.object().put("runId", paths.runId()).put("source", "sdk")
                    .put("workflow", "lr-sweep").put("baseDir", tmp.getRoot().toString());
            started.putObject("inputs").putArray("args").add("find the best lr");
            started.putObject("budgets").put("maxSteps", 50);
            started.putObject("sdk").put("lang", "python").put("version", "0.1.0");
            log.append(RecordType.RUN_STARTED, started);
            log.append(RecordType.TOOL_INTENT, intent(paths, 0, "ask_model"));
            log.append(RecordType.TOOL_RESULT, Json.object().put("key", key(paths, 0)).put("status", "OK")
                    .put("output", "train lr=0.01").put("reused", false));
            log.append(RecordType.TOOL_INTENT, intent(paths, 1, "publish"));
            log.append(RecordType.TOOL_STARTED, Json.object().put("key", key(paths, 1)).put("attempt", 1));
        }
        return paths;
    }

    private static String key(RunPaths paths, int step) {
        return paths.runId() + ":" + step + ":0";
    }

    private static ObjectNode intent(RunPaths paths, int step, String tool) {
        ObjectNode d = Json.object().put("key", key(paths, step)).put("step", step).put("index", 0).put("tool", tool);
        d.putObject("args").put("x", step);
        return d;
    }

    @Test
    public void eachToolIntentOpensOneSdkStep() {
        RunState state = RunState.fold(StepLog.readOnly(writeSdkRun().wal()));
        assertTrue(state.sdk());
        assertEquals(2, state.steps().size());
        assertTrue(state.steps().get(0).finished());
        assertFalse(state.steps().get(1).finished());
        assertTrue(state.steps().get(1).intents().get(0).uncertain());
        assertEquals(RunState.Status.RUNNING, state.status());
    }

    @Test
    public void summaryShowsWorkflowAndNeverOffersAJavaResume() {
        ObjectNode s = RunView.summary(writeSdkRun());
        assertEquals("sdk", s.path("source").asText());
        assertEquals("lr-sweep", s.path("job").asText());
        assertTrue(s.path("goal").asText().contains("find the best lr"));
        assertEquals(50, s.path("budget").path("maxSteps").asInt());
        assertEquals(2, s.path("toolCalls").asInt());
        assertEquals(1, s.path("toolCallsDone").asInt());
        assertTrue(s.path("interrupted").asBoolean());
        assertFalse(s.path("resumable").asBoolean());
    }

    @Test
    public void javaWorkerRefusesToContinueAnSdkRun() {
        RunPaths paths = writeSdkRun();
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> AgentRuntime.execute(paths,
                job -> { throw new AssertionError("must not build an LLM for an SDK run"); },
                AgentRuntime.Options.defaults(false)));
        assertTrue(e.getMessage().contains("running your script again"));
        assertEquals("the log is untouched", 5, StepLog.readOnly(paths.wal()).size());
    }

    @Test
    public void traceNamesTheWorkflow() {
        Path wal = writeSdkRun().wal();
        assertEquals("Run started: lr-sweep (python)", RunView.describeAll(StepLog.readOnly(wal)).get(0));
    }
}
