// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.log.StepLog;
import dev.amritap.purrsist.testing.SdkRunFixture;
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
        return SdkRunFixture.waitingForApproval(new RunPaths(tmp.getRoot().toPath(), "run-sdk-1"));
    }

    @Test
    public void eachToolIntentOpensOneSdkStep() {
        RunState state = RunState.fold(StepLog.readOnly(writeSdkRun().wal()));
        assertTrue(state.sdk());
        assertEquals(2, state.steps().size());
        assertTrue(state.steps().get(0).finished());
        assertFalse(state.steps().get(1).finished());
        assertTrue(state.steps().get(1).intents().get(0).waitingForApproval());
        assertEquals(RunState.Status.WAITING_APPROVAL, state.status());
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
        assertEquals("waiting", s.path("state").asText());
        assertEquals(1, s.path("pendingApprovals").size());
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
