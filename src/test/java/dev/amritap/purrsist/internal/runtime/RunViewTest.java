// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.ChildEnv;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.Text;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class RunViewTest {

    private static ObjectNode run(String status, boolean interrupted, int done, int calls, int steps) {
        ObjectNode r = Json.object().put("status", status).put("interrupted", interrupted)
                .put("toolCalls", calls).put("toolCallsDone", done).put("steps", steps).put("tokens", 0);
        r.putObject("budget").put("maxSteps", 10).put("maxTokens", 1000);
        RunView.addDisplayState(r);
        return r;
    }

    @Test
    public void displayStateIsWorkedOutOnceForEveryView() {
        assertEquals("waiting", run("WAITING_APPROVAL", false, 1, 2, 1).path("state").asText());
        assertEquals("interrupted", run("RUNNING", true, 1, 2, 1).path("state").asText());
        assertEquals("running", run("RUNNING", false, 1, 2, 1).path("state").asText());
        assertEquals(50, run("RUNNING", false, 5, 10, 1).path("progress").asInt());
        assertEquals(96, run("RUNNING", false, 10, 10, 1).path("progress").asInt());
        assertEquals(100, run("COMPLETED", false, 5, 10, 1).path("progress").asInt());
        ObjectNode heavy = run("RUNNING", false, 0, 0, 8);
        assertEquals(80, heavy.path("budgetUsed").asInt());
        assertEquals(2, heavy.path("weight").asInt());
        assertEquals(0, run("RUNNING", false, 0, 0, 2).path("weight").asInt());
    }

    @Test
    public void shortenKeepsOneLineWithinTheLimit() {
        assertEquals("a b", Text.shorten("a\n  b", 10));
        assertEquals("abcdefg...", Text.shorten("abcdefghijklmnop", 10));
    }

    @Test
    public void toolProcessesNeverGetPurrsistsLlmKey() {
        ProcessBuilder builder = new ProcessBuilder("true");
        builder.environment().put("GEMINI_API_KEY", "secret");
        builder.environment().put("WANDB_API_KEY", "theirs");
        ChildEnv.forTool(builder);
        assertFalse(builder.environment().containsKey("GEMINI_API_KEY"));
        assertEquals("a tool's own keys stay", "theirs", builder.environment().get("WANDB_API_KEY"));
    }
}
