// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.tui;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.runtime.RunView;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class TerminalViewTest {

    private static ObjectNode run(String status, int done, int calls, int steps) {
        ObjectNode r = Json.object();
        r.put("runId", "r1").put("job", "toy").put("goal", "Find the best learning rate")
                .put("status", status).put("interrupted", false).put("resumable", false)
                .put("toolCalls", calls).put("toolCallsDone", done).put("toolCallsFailed", 0)
                .put("steps", steps).put("tokens", 0).put("resumes", 0).put("reusedResults", 0);
        r.putObject("budget").put("maxSteps", 10).put("maxTokens", 1000);
        r.putArray("pendingApprovals");
        RunView.addDisplayState(r);
        return r;
    }

    @Test
    public void drawsARunWithColourAndPendingApproval() {
        ObjectNode r = run("WAITING_APPROVAL", 3, 4, 3);
        ((ArrayNode) r.get("pendingApprovals")).addObject().put("key", "r1:2:0~repeat1")
                .put("tool", "tracker__log_experiment").put("repeat", true);
        ArrayNode events = Json.array();
        events.addObject().put("at", 0L).put("text", "About to run: train lr=0.003 seed=1");
        String screen = new TerminalView(true).run(r, events, 8);
        assertTrue(screen.contains("WAITING FOR YOU"));
        assertTrue(screen.contains("Run again? tracker: log_experiment"));
        assertTrue(screen.contains("▀"));
        assertTrue("24-bit colour codes", screen.contains("\u001b[38;2;"));
        assertTrue(screen.contains("About to run: train lr=0.003 seed=1"));
    }

    @Test
    public void plainModeHasNoEscapeCodes() {
        String screen = new TerminalView(false).run(run("COMPLETED", 4, 4, 4), Json.array(), 8);
        assertFalse(screen.contains("\u001b"));
        assertTrue(screen.contains("[COMPLETED]"));
        String list = new TerminalView(false).list(List.of(run("RUNNING", 1, 4, 1)));
        assertFalse(list.contains("\u001b"));
        assertTrue(list.contains("r1"));
    }
}
