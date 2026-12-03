// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.bench;

import com.fasterxml.jackson.databind.JsonNode;
import dev.amritap.purrsist.cli.Main;
import dev.amritap.purrsist.internal.WorkerProcess;
import dev.amritap.purrsist.internal.log.JsonlFile;
import dev.amritap.purrsist.internal.log.LogBenchmark;
import dev.amritap.purrsist.internal.log.StepLog;
import dev.amritap.purrsist.internal.runtime.Approvals;
import dev.amritap.purrsist.internal.runtime.RunPaths;
import dev.amritap.purrsist.internal.runtime.RunView;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * Proves the crash-safety claims by actually crashing, hundreds of times.
 *
 * For each trial it starts a real worker process running a sweep, waits a random
 * time, and kills it with SIGKILL (kill -9) together with any training script it
 * started, which is as close to pulling the power cord as software can get. Then
 * it starts the worker again, up to --kills times, and finally lets it finish.
 *
 * After every trial it checks the invariants:
 *   - the run completed
 *   - the report was published exactly once
 *   - the report is byte-identical to a run that never crashed
 *   - exactly one stored result per successful training run
 * and measures the cost of crashing: extra script executions and repeated LLM calls.
 *
 * --naive runs the same trials WITHOUT using the log: after each kill it deletes
 * the run and starts over. That is how most agent scripts behave today, and it is
 * the baseline the durable numbers are compared against.
 *
 * --mcp adds an experiment tracker reached over MCP: every successful run is logged
 * there, and the tracker has no idempotency key. Then it also counts duplicate and
 * missing tracker entries. When Purrsist asks "this call may have run, run it again?",
 * the simulated person answers no (they cannot see inside the tracker). With
 * --mcp-keys the tracker de-duplicates on Purrsist's key, so repeats are safe and
 * Purrsist repeats them without asking.
 */
public final class CrashTester {

    private static final String MCP_TOOLS = """
              mcp:
                servers:
                  tracker:
                    command: [python3, tracker_server.py, --data, tracker-data%s]
                    tools: [log_experiment]
                    honorsIdempotencyKey: %s
            """;
    private static final String JOB = """
            name: bench-sweep
            goal: crash benchmark
            tools:
              run_script:
                scripts:
                  train:
                    command: [python3, toy_train.py]
                    params: {lr: number, seed: integer}
              summarize_results: {}
              publish_report: {outputDir: reports}
            %sapproval: [publish_report]
            budgets:
              maxSteps: 10
              maxTokens: 1000
              toolTimeoutSeconds: 120
              maxRetriesPerTool: 1
              retryBackoffMillis: [0]
              approvalPollMillis: 25
            llm:
              provider: scripted
              sweep:
                script: train
                metric: val_acc
                reportTitle: Crash benchmark sweep
                grid: {lr: [0.0003, 0.003, 0.03, 0.5], seed: [1, 2]}
            %s""";
    private static final int EXPECTED_RESULTS = 6; // 8 runs, the 2 with lr=0.5 fail on purpose

    private record Trial(String runId, boolean completed, int kills, int launches, long publishCount,
                         boolean reportIdentical, long resultFiles, int executions, int llmCalls,
                         long millis, String problem, long trackerEntries, long trackerDistinct) {
    }

    private final Path work;
    private final boolean naive;
    private final int maxKills;
    private final Random random;
    private final List<String> javaCommand;
    /** If set, the first launch of every trial dies at exactly this point (PURRSIST_CRASH_AT). */
    private final String targetedCrash;
    private final boolean mcp;
    private final boolean mcpKeys;

    private CrashTester(Path work, boolean naive, int maxKills, long seed, String targetedCrash,
                        boolean mcp, boolean mcpKeys) {
        this.work = work;
        this.naive = naive;
        this.mcp = mcp;
        this.mcpKeys = mcpKeys;
        this.maxKills = maxKills;
        this.targetedCrash = targetedCrash;
        this.random = new Random(seed);
        this.javaCommand = WorkerProcess.javaCommand();
    }

    public static int main(Main.Args args, Path ignoredRunsDir) throws InterruptedException {
        if (args.flag("log")) {
            System.out.println(LogBenchmark.run(Integer.parseInt(args.option("records", "2000"))));
            return 0;
        }
        int trials = Integer.parseInt(args.option("trials", "100"));
        // --targeted: instead of random kills, die right after the report was published
        // but before that was logged. Tool executions in this sweep: 8 training runs,
        // then summarize (#9), then publish (#10). Random kills rarely hit this
        // few-millisecond window, so it gets its own deterministic test.
        String targeted = args.flag("targeted") ? "TOOL_EXEC:10" : null;
        int kills = targeted != null ? 0 : Integer.parseInt(args.option("kills", "3"));
        long seed = Long.parseLong(args.option("seed", "42"));
        boolean naive = args.flag("naive");
        boolean mcpKeys = args.flag("mcp-keys");
        boolean mcp = mcpKeys || args.flag("mcp");
        String suffix = (naive ? "-naive" : "") + (targeted != null ? "-targeted" : "")
                + (mcpKeys ? "-mcp-keys" : mcp ? "-mcp" : "");
        Path work = Path.of(args.option("work", "bench-work" + suffix));
        Path out = Path.of(args.option("out", "bench-results" + suffix + ".md"));
        Path script = Path.of("examples/sweep/toy_train.py");
        if (!Files.exists(script)) {
            System.err.println("Run `purrsist bench` from the repository root (needs examples/sweep/toy_train.py)");
            return 1;
        }
        if (mcp && targeted != null) {
            System.err.println("--targeted and --mcp cannot be combined");
            return 1;
        }
        return new CrashTester(work, naive, kills, seed, targeted, mcp, mcpKeys).runAll(trials, script, out);
    }

    private int runAll(int trials, Path script, Path out) throws InterruptedException {
        prepareWorkspace(script);
        System.out.println("Baseline run (no crashes)...");
        Trial baseline = runTrial("baseline", 0, Long.MAX_VALUE, null);
        if (!baseline.completed()) {
            System.err.println("Baseline did not complete: " + baseline.problem());
            return 1;
        }
        String expectedReport = readReport("baseline");
        long budget = Math.max(baseline.millis(), 500);
        System.out.printf("Baseline took %d ms, %d script executions, %d LLM calls%n",
                baseline.millis(), baseline.executions(), baseline.llmCalls());

        List<Trial> results = new ArrayList<>();
        for (int i = 1; i <= trials; i++) {
            String runId = String.format(Locale.ROOT, "trial-%04d", i);
            Trial t = runTrial(runId, maxKills, budget, expectedReport);
            results.add(t);
            System.out.printf("%s  kills=%d  published=%d  identical=%s  executions=%d  llm=%d%s  %s%n",
                    runId, t.kills(), t.publishCount(), t.reportIdentical(), t.executions(), t.llmCalls(),
                    mcp ? "  tracker=" + t.trackerEntries() + "/" + t.trackerDistinct() : "",
                    t.problem() == null ? "ok" : "PROBLEM: " + t.problem());
        }
        String table = summarise(baseline, results);
        System.out.println();
        System.out.println(table);
        try {
            Files.writeString(out, table);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write " + out, e);
        }
        System.out.println("Written to " + out);
        boolean allGood = results.stream().allMatch(t -> t.problem() == null);
        return naive || allGood ? 0 : 1;
    }

    private void prepareWorkspace(Path script) {
        try {
            deleteTree(work);
            Files.createDirectories(work.resolve("counters"));
            Files.createDirectories(work.resolve("logs"));
            String tools = mcp ? MCP_TOOLS.formatted(mcpKeys ? ", --honor-keys" : "", mcpKeys) : "";
            String logTool = mcp ? "    logTool: tracker__log_experiment\n" : "";
            Files.writeString(work.resolve("job.yaml"), JOB.formatted(tools, logTool));
            Files.copy(script, work.resolve("toy_train.py"));
            if (mcp) {
                Files.copy(Path.of("examples/mcp-tracker/tracker_server.py"), work.resolve("tracker_server.py"));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not prepare " + work, e);
        }
    }

    private Trial runTrial(String runId, int killsAllowed, long budgetMillis, String expectedReport)
            throws InterruptedException {
        // In naive mode every restart is a brand-new run with a new id: without the log
        // there is no stable step identity, so idempotency keys (runId:step:index) are
        // lost too. That is what "restart from scratch" really means for an agent.
        AtomicReference<RunPaths> current = new AtomicReference<>(new RunPaths(work.resolve("runs"), runId));
        AtomicBoolean done = new AtomicBoolean(false);
        Thread approver = startAutoApprover(current, done);
        long start = System.nanoTime();
        int kills = 0;
        int launches = 0;
        String problem = null;
        boolean completed = false;
        List<String> command = command("run", work.resolve("job.yaml").toString(), "--run-id", runId);
        try {
            while (true) {
                Process process = start(command, runId, launches == 0 && expectedReport != null ? targetedCrash : null);
                launches++;
                boolean killed = false;
                if (kills < killsAllowed) {
                    long delay = (long) (random.nextDouble() * budgetMillis);
                    if (!process.waitFor(delay, TimeUnit.MILLISECONDS)) {
                        killTree(process);
                        killed = true;
                    }
                } else if (!process.waitFor(5, TimeUnit.MINUTES)) {
                    killTree(process);
                    problem = "worker did not finish within 5 minutes";
                    break;
                }
                // Exit 137 at a targeted crash point means the worker halted itself: also a kill.
                if (killed || (process.exitValue() == 137 && targetedCrash != null)) {
                    kills++;
                    command = nextCommand(runId, current, kills);
                    continue;
                }
                int exit = process.exitValue();
                if (exit == 0) {
                    completed = true;
                } else {
                    problem = "worker exited with code " + exit + " (see " + work.resolve("logs") + ")";
                }
                break;
            }
        } finally {
            done.set(true);
            approver.join();
        }
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        RunPaths finalPaths = current.get();

        long published = JsonlFile.readAll(work.resolve("reports/published.jsonl")).stream()
                .map(e -> e.path("runId").asText())
                .filter(id -> id.equals(runId) || id.startsWith(runId + "-r"))
                .count();
        boolean identical = expectedReport == null || expectedReport.equals(readReport(finalPaths.runId()));
        long results = countResultFiles(finalPaths);
        int executions = JsonlFile.readAll(counter(runId, "exec")).size();
        int llmCalls = JsonlFile.readAll(counter(runId, "llm")).size();
        if (completed) {
            try {
                StepLog.readOnly(finalPaths.wal()); // must still be a valid log
            } catch (RuntimeException e) {
                problem = "log unreadable after crashes: " + e.getMessage();
            }
        }
        long[] tracker = trackerEntries(runId);
        if (problem == null && mcp && !naive && tracker[0] != tracker[1]) {
            problem = "tracker has " + (tracker[0] - tracker[1]) + " duplicate entries";
        } else if (problem == null && published != 1) {
            problem = "published " + published + " times";
        } else if (problem == null && !identical) {
            problem = "report differs from the no-crash baseline";
        } else if (problem == null && results != EXPECTED_RESULTS) {
            problem = results + " result files, expected " + EXPECTED_RESULTS;
        }
        return new Trial(runId, completed, kills, launches, published, identical, results,
                executions, llmCalls, millis, problem, tracker[0], tracker[1]);
    }

    /** {entries logged for this trial, distinct runs among them}. Duplicates = the difference. */
    private long[] trackerEntries(String runId) {
        if (!mcp) {
            return new long[] {0, 0};
        }
        List<JsonNode> mine = JsonlFile.readAll(work.resolve("tracker-data/experiments.jsonl")).stream()
                .filter(e -> e.path("key").asText().startsWith(runId + ":")
                        || e.path("key").asText().startsWith(runId + "-r"))
                .toList();
        long distinct = mine.stream().map(e -> e.path("params").asText()).distinct().count();
        return new long[] {mine.size(), distinct};
    }

    /** What to run after a kill. */
    private List<String> nextCommand(String runId, AtomicReference<RunPaths> current, int kills) {
        if (naive) {
            deleteTree(current.get().runDir());
            RunPaths fresh = new RunPaths(work.resolve("runs"), runId + "-r" + kills);
            current.set(fresh);
            return command("run", work.resolve("job.yaml").toString(), "--run-id", fresh.runId());
        }
        // A kill before the run was created leaves nothing to resume, so start it again.
        return Files.exists(current.get().wal())
                ? command("resume", runId)
                : command("run", work.resolve("job.yaml").toString(), "--run-id", runId);
    }

    /** Plays the person at the dashboard: approves the publish step as soon as it is requested. */
    private Thread startAutoApprover(AtomicReference<RunPaths> current, AtomicBoolean done) {
        Thread t = new Thread(() -> {
            while (!done.get()) {
                try {
                    RunPaths paths = current.get();
                    if (Files.exists(paths.wal())) {
                        for (JsonNode p : RunView.summary(paths).path("pendingApprovals")) {
                            String key = p.path("key").asText();
                            if (Approvals.find(paths.approvals(), key).isEmpty()) {
                                // "Run it again?" after a crash: a person who cannot see inside
                                // the tracker plays safe and says no.
                                boolean approve = !p.path("repeat").asBoolean(false);
                                Approvals.record(paths.approvals(), key, approve, "bench");
                            }
                        }
                    }
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (RuntimeException e) {
                    // The run folder can vanish mid-read in naive mode; try again next tick.
                    if (!naive) {
                        System.err.println("[approver] " + e.getMessage());
                    }
                }
            }
        }, "auto-approver");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private List<String> command(String... args) {
        List<String> cmd = new ArrayList<>(javaCommand);
        cmd.addAll(List.of(args));
        cmd.add("--runs-dir");
        cmd.add(work.resolve("runs").toString());
        return cmd;
    }

    private Process start(List<String> command, String runId, String crashAt) {
        ProcessBuilder builder = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(work.resolve("logs").resolve(runId + ".log").toFile()));
        builder.environment().put("PURRSIST_TOY_SLEEP", "0.15");
        builder.environment().put("TRACKER_SLOW", "0.05"); // widens the in-call window, like a network hop
        if (crashAt != null) {
            builder.environment().put("PURRSIST_CRASH_AT", crashAt);
        }
        builder.environment().put("PURRSIST_BENCH_EXEC_COUNTER", counter(runId, "exec").toAbsolutePath().toString());
        builder.environment().put("PURRSIST_BENCH_LLM_COUNTER", counter(runId, "llm").toAbsolutePath().toString());
        try {
            return builder.start();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not start worker", e);
        }
    }

    /** SIGKILL the worker and any script it launched, like a power cut would. */
    private static void killTree(Process process) throws InterruptedException {
        List<ProcessHandle> children = process.descendants().toList();
        process.destroyForcibly();
        children.forEach(ProcessHandle::destroyForcibly);
        process.waitFor();
    }

    private Path counter(String runId, String kind) {
        return work.resolve("counters").resolve(runId + "." + kind + ".jsonl");
    }

    private String readReport(String runId) {
        Path file = work.resolve("reports").resolve(runId + ".md");
        try {
            return Files.exists(file) ? Files.readString(file) : "";
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + file, e);
        }
    }

    private static long countResultFiles(RunPaths paths) {
        Path dir = paths.runDir().resolve("results");
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.getFileName().toString().endsWith(".json")).count();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not list " + dir, e);
        }
    }

    private String summarise(Trial baseline, List<Trial> trials) {
        int n = trials.size();
        int crashed = (int) trials.stream().filter(t -> t.kills() > 0).count();
        int kills = trials.stream().mapToInt(Trial::kills).sum();
        long completed = trials.stream().filter(Trial::completed).count();
        long duplicatePublishes = trials.stream().mapToLong(t -> Math.max(0, t.publishCount() - 1)).sum();
        long trialsWithDuplicates = trials.stream().filter(t -> t.publishCount() > 1).count();
        long notIdentical = trials.stream().filter(t -> !t.reportIdentical()).count();
        long extraExec = trials.stream().mapToLong(t -> t.executions() - baseline.executions()).sum();
        long extraLlm = trials.stream().mapToLong(t -> t.llmCalls() - baseline.llmCalls()).sum();
        long problems = trials.stream().filter(t -> t.problem() != null).count();
        double avgExtraExecPerKill = kills == 0 ? 0 : (double) extraExec / kills;
        double avgExtraLlmPerKill = kills == 0 ? 0 : (double) extraLlm / kills;

        StringBuilder md = new StringBuilder();
        md.append("## Crash benchmark: ").append(naive ? "naive restart (no log)" : "Purrsist (durable resume)")
                .append(targetedCrash != null ? ", targeted crash right after publishing" : "")
                .append("\n\n");
        md.append("Sweep of 8 training runs (2 fail on purpose), scripted planner, publish needs approval.\n");
        if (mcp) {
            md.append(mcpKeys
                    ? "Each successful run is logged to an MCP tracker that de-duplicates on Purrsist's key.\n"
                    : "Each successful run is logged to an MCP tracker with no idempotency key; when Purrsist "
                    + "asks whether to repeat an interrupted call, the answer is no.\n");
        }
        if (targetedCrash != null) {
            md.append("Each trial: the worker dies right after the report is published but before that is ")
                    .append("logged (").append(targetedCrash).append("), then is restarted and run to the end.\n\n");
        } else {
            md.append("Each trial: up to ").append(maxKills)
                    .append(" SIGKILLs of the worker and its script at random moments, then run to the end.\n\n");
        }
        md.append("| Measure | Value |\n|---|---:|\n");
        row(md, "Trials", n);
        row(md, "Trials that were killed at least once", crashed);
        row(md, "Total SIGKILLs", kills);
        row(md, "Trials completed", completed);
        row(md, "Trials that published the report more than once", trialsWithDuplicates);
        row(md, "Duplicate publishes in total", duplicatePublishes);
        row(md, "Reports different from the no-crash baseline", notIdentical);
        row(md, "Extra script executions caused by crashes", extraExec);
        md.append("| Extra script executions per kill | ").append(String.format(Locale.ROOT, "%.2f", avgExtraExecPerKill)).append(" |\n");
        row(md, "Extra LLM calls caused by crashes", extraLlm);
        md.append("| Extra LLM calls per kill | ").append(String.format(Locale.ROOT, "%.2f", avgExtraLlmPerKill)).append(" |\n");
        if (mcp) {
            long entries = trials.stream().mapToLong(Trial::trackerEntries).sum();
            long distinct = trials.stream().mapToLong(Trial::trackerDistinct).sum();
            long expected = (long) n * EXPECTED_RESULTS;
            row(md, "MCP tracker entries expected (6 per trial)", expected);
            row(md, "Duplicate tracker entries", entries - distinct);
            row(md, "Missing tracker entries", expected - distinct);
            row(md, "Trials with a duplicate tracker entry",
                    trials.stream().filter(t -> t.trackerEntries() > t.trackerDistinct()).count());
        }
        row(md, "Trials with any invariant broken", problems);
        md.append("\nBaseline (no crash): ").append(baseline.executions()).append(" script executions, ")
                .append(baseline.llmCalls()).append(" LLM calls, ").append(baseline.millis()).append(" ms.\n");
        md.append("Machine: ").append(System.getProperty("os.name")).append(", Java ")
                .append(System.getProperty("java.version")).append(", ")
                .append(Runtime.getRuntime().availableProcessors()).append(" CPUs.\n");
        return md.toString();
    }

    private static void row(StringBuilder md, String label, long value) {
        md.append("| ").append(label).append(" | ").append(value).append(" |\n");
    }

    private static void deleteTree(Path root) {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not delete " + root, e);
        }
    }
}
