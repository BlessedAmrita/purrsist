// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.WorkerProcess;
import dev.amritap.purrsist.internal.runtime.Approvals;
import dev.amritap.purrsist.internal.runtime.RunPaths;
import dev.amritap.purrsist.internal.runtime.RunView;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * `purrsist demo`: a one-minute guided crash and recovery, for showing someone
 * what Purrsist does without explaining it.
 *
 * It runs the toy sweep in a separate worker process that is set to die right
 * after a training run finishes but before the result is logged (the most
 * dangerous moment), then resumes it, approves the publish step, and prints
 * what was saved.
 */
final class Demo {

    private static final Path JOB = Path.of("examples/sweep/toy-sweep.yaml");
    private static final int CRASH_AFTER_RUN = 5;

    private Demo() {
    }

    static int run(Path runsDir) throws InterruptedException {
        if (!Files.exists(JOB)) {
            System.err.println("Run `purrsist demo` from the repository root (needs " + JOB + ")");
            return Main.ERROR;
        }
        String runId = "demo-" + RunPaths.newRunId().substring("run-".length());
        RunPaths paths = new RunPaths(runsDir, runId);
        Path log = runsDir.resolve(runId + "-demo.log");
        Map<String, String> pace = Map.of("PURRSIST_TOY_SLEEP", "0.25");

        System.out.println();
        System.out.println("PURRSIST DEMO: crash a run on purpose, then watch it recover");
        System.out.println("-----------------------------------------------------------");

        step(1, "Starting a sweep of 12 training runs (run id " + runId + ").");
        System.out.println("     The worker is set to die with no warning right after training run "
                + CRASH_AFTER_RUN + " finishes,");
        System.out.println("     before that result is written to the log. This is the most dangerous moment.");
        Process first = WorkerProcess.start(
                List.of("run", JOB.toString(), "--run-id", runId, "--no-wait", "--runs-dir", runsDir.toString()),
                log, withCrash(pace));
        int exit = first.waitFor();
        ObjectNode s = RunView.summary(paths);
        System.out.println("     -> worker died (exit code " + exit + ") after "
                + s.path("realExecutions").asInt() + " training runs. Memory is gone; the log is not.");

        step(2, "Resuming from the log.");
        WorkerProcess.start(List.of("resume", runId, "--no-wait", "--runs-dir", runsDir.toString()), log, pace)
                .waitFor();
        s = RunView.summary(paths);
        // Report what the log says happened, never a canned message.
        System.out.println(s.path("reusedResults").asInt() > 0
                ? "     -> training run " + CRASH_AFTER_RUN + " was found finished on disk and reused, not trained again."
                : "     -> no finished result needed reusing this time.");
        System.out.println("WAITING_APPROVAL".equals(s.path("status").asText())
                ? "     -> paused: publishing the report needs a person's approval."
                : "     -> status now: " + s.path("status").asText());

        step(3, "Approving the publish step (this is what the dashboard's Approve button does).");
        for (JsonNode pending : s.path("pendingApprovals")) {
            Approvals.record(paths.approvals(), pending.path("key").asText(), true, "demo");
        }

        step(4, "Resuming again to finish.");
        WorkerProcess.start(List.of("resume", runId, "--no-wait", "--runs-dir", runsDir.toString()), log, pace)
                .waitFor();
        s = RunView.summary(paths);

        System.out.println();
        System.out.println("RESULT");
        System.out.printf("  Status:                     %s%n", s.path("status").asText());
        System.out.printf("  Training runs executed:     %d (the sweep needs 12; none repeated)%n",
                s.path("realExecutions").asInt());
        System.out.printf("  Results reused after crash: %d%n", s.path("reusedResults").asInt());
        System.out.printf("  Times picked up again:      %d%n", s.path("resumes").asInt());
        if (s.has("reportFile")) {
            System.out.println("  Report:                     examples/sweep/" + s.path("reportFile").asText());
        }
        System.out.println();
        System.out.println("See every step:   purrsist trace " + runId);
        System.out.println("See it visually:  purrsist serve");
        return "COMPLETED".equals(s.path("status").asText()) ? Main.OK : Main.ERROR;
    }

    private static Map<String, String> withCrash(Map<String, String> base) {
        return Map.of("PURRSIST_TOY_SLEEP", base.get("PURRSIST_TOY_SLEEP"),
                "PURRSIST_CRASH_AT", "TOOL_EXEC:" + CRASH_AFTER_RUN);
    }

    private static void step(int n, String text) {
        System.out.println();
        System.out.println(n + "/4  " + text);
    }
}
