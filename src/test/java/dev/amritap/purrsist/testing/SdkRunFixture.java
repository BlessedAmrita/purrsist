// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.testing;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.log.RecordType;
import dev.amritap.purrsist.internal.log.StepLog;
import dev.amritap.purrsist.internal.runtime.RunPaths;

/**
 * Writes the log of an SDK run, shaped as docs/LOG_FORMAT.md describes: workflow
 * "lr-sweep", step 0 finished, step 1 ("publish") waiting for approval. The cross-language
 * tests in sdk/python check that the Python SDK writes this same shape.
 */
public final class SdkRunFixture {

    private SdkRunFixture() {
    }

    public static String key(RunPaths paths, int step) {
        return paths.runId() + ":" + step + ":0";
    }

    public static RunPaths waitingForApproval(RunPaths paths) {
        try (StepLog log = StepLog.openForWrite(paths.wal())) {
            ObjectNode started = Json.object().put("runId", paths.runId()).put("source", "sdk")
                    .put("workflow", "lr-sweep").put("baseDir", paths.runsDir().toString());
            started.putObject("inputs").putArray("args").add("find the best lr");
            started.putObject("budgets").put("maxSteps", 50);
            started.putObject("sdk").put("lang", "python").put("version", "0.1.0");
            log.append(RecordType.RUN_STARTED, started);
            log.append(RecordType.TOOL_INTENT, intent(paths, 0, "ask_model"));
            log.append(RecordType.TOOL_RESULT, Json.object().put("key", key(paths, 0)).put("status", "OK")
                    .put("output", "train lr=0.01").put("reused", false));
            log.append(RecordType.TOOL_INTENT, intent(paths, 1, "publish"));
            log.append(RecordType.APPROVAL_REQUESTED, Json.object().put("key", key(paths, 1)).put("tool", "publish"));
        }
        return paths;
    }

    private static ObjectNode intent(RunPaths paths, int step, String tool) {
        ObjectNode d = Json.object().put("key", key(paths, step)).put("step", step).put("index", 0).put("tool", tool);
        d.putObject("args").put("x", step);
        return d;
    }
}
