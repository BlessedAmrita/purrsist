// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.spi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;

/**
 * What a tool returns.
 *
 * @param status    how it ended
 * @param output    small JSON shown to the agent (keep it small: it is stored in the log)
 * @param reason    human-readable explanation when status is not OK
 * @param retryable true if trying again might succeed (timeouts, crashes), false if it
 *                  never will (bad arguments, a script that declared failure)
 * @param reused    true if the tool found its result already on disk from before a crash
 *                  and did not run again. Counted by the crash tester.
 */
public record ToolResult(ToolStatus status, JsonNode output, String reason,
                         boolean retryable, boolean reused) {

    public static ToolResult ok(JsonNode output) {
        return new ToolResult(ToolStatus.OK, output, null, false, false);
    }

    public static ToolResult okEmpty(JsonNode output, String reason) {
        return new ToolResult(ToolStatus.OK_EMPTY, output, reason, false, false);
    }

    public static ToolResult failed(String reason, boolean retryable) {
        return new ToolResult(ToolStatus.FAILED, NullNode.getInstance(), reason, retryable, false);
    }

    public static ToolResult timedOut(String reason) {
        return new ToolResult(ToolStatus.TIMED_OUT, NullNode.getInstance(), reason, true, false);
    }

    public static ToolResult denied(String reason) {
        return new ToolResult(ToolStatus.DENIED, NullNode.getInstance(), reason, false, false);
    }

    public ToolResult asReused() {
        return new ToolResult(status, output, reason, retryable, true);
    }

    public boolean succeeded() {
        return status == ToolStatus.OK || status == ToolStatus.OK_EMPTY;
    }
}
