// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.runtime;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * Where a run's files live: runs/RUN_ID/...
 *
 * steps.wal        the write-ahead log (written only by the worker)
 * approvals.jsonl  human decisions (written by dashboard/CLI, read by the worker)
 * executions.jsonl one line per real script execution (for measuring re-runs)
 * results/         finished tool results, one file per idempotency key
 * logs/            script output
 * control.jsonl    requests from people, e.g. cancel (written by dashboard/CLI)
 * children.jsonl   PIDs of scripts the worker started, to stop orphans after a crash
 * run.lock         held by the active worker
 *
 * Run IDs are checked against a strict pattern because they become folder
 * names. Without the check, an ID like "../../etc" could write outside runs/.
 */
public record RunPaths(Path runsDir, String runId) {

    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,80}");

    public RunPaths {
        if (!SAFE_ID.matcher(runId).matches() || runId.contains("..")) {
            throw new IllegalArgumentException("Invalid run id '" + runId
                    + "': use letters, digits, '.', '_' or '-' (max 81 chars)");
        }
    }

    public static String newRunId() {
        String time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        byte[] random = new byte[2];
        ThreadLocalRandom.current().nextBytes(random);
        return "run-" + time + "-" + HexFormat.of().formatHex(random);
    }

    public Path runDir() {
        return runsDir.resolve(runId);
    }

    public Path wal() {
        return runDir().resolve("steps.wal");
    }

    public Path approvals() {
        return runDir().resolve("approvals.jsonl");
    }

    public Path executions() {
        return runDir().resolve("executions.jsonl");
    }

    public Path control() {
        return runDir().resolve("control.jsonl");
    }

    public Path children() {
        return runDir().resolve("children.jsonl");
    }

    public Path workerLog() {
        return runDir().resolve("worker.log");
    }

    public Path lock() {
        return runDir().resolve("run.lock");
    }
}
