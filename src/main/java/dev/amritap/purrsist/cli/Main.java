// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.bench.CrashTester;
import dev.amritap.purrsist.internal.ChildEnv;
import dev.amritap.purrsist.internal.Text;
import dev.amritap.purrsist.internal.Version;
import dev.amritap.purrsist.internal.log.LogRecord;
import dev.amritap.purrsist.internal.log.StepLog;
import dev.amritap.purrsist.internal.runtime.AgentRuntime;
import dev.amritap.purrsist.internal.runtime.Approvals;
import dev.amritap.purrsist.internal.runtime.Control;
import dev.amritap.purrsist.internal.runtime.RunState;
import dev.amritap.purrsist.internal.runtime.RunPaths;
import dev.amritap.purrsist.internal.runtime.RunView;
import dev.amritap.purrsist.job.JobException;
import dev.amritap.purrsist.job.JobLoader;
import dev.amritap.purrsist.job.JobSpec;
import dev.amritap.purrsist.llm.LlmFactory;
import dev.amritap.purrsist.tools.mcp.McpConnection;
import dev.amritap.purrsist.tools.mcp.McpException;
import dev.amritap.purrsist.tools.mcp.McpServerConfig;
import dev.amritap.purrsist.tui.TerminalView;
import dev.amritap.purrsist.web.DashboardServer;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Command-line entry point.
 *
 * Exit codes: 0 completed, 1 failed or error, 2 bad usage, 3 waiting for approval.
 * Scripts and the crash tester rely on these, so they are part of the interface.
 */
public final class Main {

    static final int OK = 0;
    static final int ERROR = 1;
    static final int USAGE = 2;
    static final int WAITING = 3;
    static final int CANCELLED = 4;

    static final int DEFAULT_PORT = 7070;
    /** Without --port, serve tries DEFAULT_PORT and the next few if they are busy (like Jupyter). */
    static final int PORT_TRIES = 10;
    static final String LOOPBACK = "127.0.0.1";
    static final String EVERY_ADDRESS = "0.0.0.0";

    private static final String USAGE_TEXT = """
            Purrsist: a crash-safe runtime for long-running AI agent jobs

              purrsist run <job.yaml> [--run-id ID] [--no-wait]   start a new run
              purrsist resume <run-id> [--no-wait]                continue a stopped run
              purrsist resume --all                               continue every unfinished run
              purrsist status                                     list runs
              purrsist trace <run-id>                             readable timeline of a run
              purrsist approve <run-id> [key] [--deny]            approve (or deny) a waiting step
              purrsist cancel <run-id>                            stop a run for good
              purrsist demo                                       watch a run crash and recover (1 min)
              purrsist init <folder>                              start your own job: a job file + script template
              purrsist watch [<run-id>] [--once]                  the dashboard in this terminal
              purrsist tools <job.yaml>                           list what the job's MCP servers offer
              purrsist serve [--host 127.0.0.1] [--port 7070]     open the dashboard (next free port if busy)
              purrsist version                                    print the version
              purrsist bench [--trials 100] [--naive]             crash-test with random kill -9
              purrsist bench --targeted [--naive]                 crash exactly after publishing
              purrsist bench --mcp [--mcp-keys] [--naive]         same, with an MCP tracker in the loop
              purrsist bench --log                                measure the cost of fsync

            Common option: --runs-dir DIR (default: $PURRSIST_RUNS_DIR, else ./runs)
            --no-wait: stop with exit code 3 when approval is needed, instead of waiting.
            Exit codes: 0 completed, 1 failed/error, 2 bad usage, 3 waiting for approval, 4 cancelled.
            """;

    private Main() {
    }

    public static void main(String[] argv) {
        System.exit(run(argv));
    }

    static int run(String[] argv) {
        if (argv.length == 0 || argv[0].equals("help") || argv[0].equals("--help")) {
            System.out.print(USAGE_TEXT);
            return argv.length == 0 ? USAGE : OK;
        }
        Args args = Args.parse(argv);
        Path runsDir = Path.of(args.option("runs-dir", defaultRunsDir()));
        try {
            return switch (args.command()) {
                case "run" -> runCommand(args, runsDir);
                case "resume" -> resumeCommand(args, runsDir);
                case "status" -> statusCommand(runsDir);
                case "trace" -> traceCommand(args, runsDir);
                case "approve" -> approveCommand(args, runsDir);
                case "cancel" -> cancelCommand(args, runsDir);
                case "demo" -> Demo.run(runsDir);
                case "init" -> Init.run(Path.of(args.positional(0, "folder")));
                case "watch" -> watchCommand(args, runsDir);
                case "version", "--version" -> {
                    System.out.println("purrsist " + Version.current());
                    yield OK;
                }
                case "tools" -> toolsCommand(args);
                case "serve" -> serveCommand(args, runsDir);
                case "bench" -> CrashTester.main(args, runsDir);
                default -> {
                    System.err.println("Unknown command '" + args.command() + "'\n");
                    System.err.print(USAGE_TEXT);
                    yield USAGE;
                }
            };
        } catch (JobException e) {
            System.err.println(e.getMessage());
            return ERROR;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("Interrupted. The run is safe: continue it with `purrsist resume`.");
            return ERROR;
        } catch (RuntimeException e) {
            System.err.println("Error: " + e.getMessage());
            return ERROR;
        }
    }

    /** The same rule as the Python SDK (docs/LOG_FORMAT.md), so both find the same runs. */
    private static String defaultRunsDir() {
        String configured = System.getenv("PURRSIST_RUNS_DIR");
        return configured == null || configured.isBlank() ? "runs" : configured.strip();
    }

    private static int runCommand(Args args, Path runsDir) throws InterruptedException {
        JobSpec job = JobLoader.load(Path.of(args.positional(0, "job file")));
        String runId = args.option("run-id", RunPaths.newRunId());
        RunPaths paths = new RunPaths(runsDir, runId);
        if (AgentRuntime.create(paths, job)) {
            System.out.println("Started run " + runId + " (" + job.name() + ")");
        } else {
            System.out.println("Run " + runId + " already exists with this job, continuing it");
        }
        return execute(paths, args);
    }

    private static int resumeCommand(Args args, Path runsDir) throws InterruptedException {
        if (args.flag("all")) {
            int worst = OK;
            for (String id : RunView.listRunIds(runsDir)) {
                ObjectNode summary = RunView.summary(new RunPaths(runsDir, id));
                String status = summary.path("status").asText();
                if (summary.path("resumable").asBoolean()) {
                    System.out.println("Resuming " + id);
                    worst = Math.max(worst, execute(new RunPaths(runsDir, id), args));
                }
            }
            return worst;
        }
        return execute(new RunPaths(runsDir, args.positional(0, "run id")), args);
    }

    private static int execute(RunPaths paths, Args args) throws InterruptedException {
        AgentRuntime.Outcome outcome;
        try {
            outcome = AgentRuntime.execute(paths, LlmFactory::create,
                    AgentRuntime.Options.defaults(!args.flag("no-wait")));
        } catch (IllegalStateException e) {
            System.err.println("Error: " + e.getMessage());
            if (!RunState.fold(StepLog.readOnly(paths.wal())).sdk()) {
                System.err.println("The run is saved. Fix this, then continue with: purrsist resume " + paths.runId());
            }
            return ERROR;
        }
        ObjectNode summary = RunView.summary(paths);
        switch (outcome) {
            case COMPLETED -> {
                System.out.println("Completed: " + summary.path("finalText").asText());
                return OK;
            }
            case CANCELLED -> {
                System.out.println("Cancelled: " + summary.path("cancelReason").asText());
                return CANCELLED;
            }
            case WAITING_APPROVAL -> {
                System.out.println("Waiting for approval. Approve with: purrsist approve " + paths.runId());
                return WAITING;
            }
            default -> {
                System.out.println("Failed: " + summary.path("failReason").asText());
                return ERROR;
            }
        }
    }

    private static int statusCommand(Path runsDir) {
        List<String> ids = RunView.listRunIds(runsDir);
        if (ids.isEmpty()) {
            System.out.println("No runs in " + runsDir);
            return OK;
        }
        System.out.printf("%-34s %-18s %-12s %s%n", "RUN", "STATUS", "TOOL CALLS", "JOB");
        for (String id : ids) {
            ObjectNode s = RunView.summary(new RunPaths(runsDir, id));
            String status = s.path("interrupted").asBoolean() ? "INTERRUPTED" : s.path("status").asText();
            if (s.path("active").asBoolean()) {
                status += "*";
            }
            System.out.printf("%-34s %-18s %-12s %s%n", id, status,
                    s.path("toolCallsDone").asInt() + "/" + s.path("toolCalls").asInt(), s.path("job").asText());
        }
        System.out.println("(* = a worker is running it right now)");
        return OK;
    }

    private static int traceCommand(Args args, Path runsDir) {
        RunPaths paths = new RunPaths(runsDir, args.positional(0, "run id"));
        if (!Files.exists(paths.wal())) {
            System.err.println("No run named " + paths.runId());
            return ERROR;
        }
        List<LogRecord> records = StepLog.readOnly(paths.wal());
        List<String> lines = RunView.describeAll(records);
        for (int i = 0; i < records.size(); i++) {
            System.out.printf("%4d  %s  %s%n", records.get(i).seq(), RunView.formatTime(records.get(i).at()), lines.get(i));
        }
        return OK;
    }

    /**
     * The dashboard in the terminal. Redraws every second until Ctrl+C, or once with
     * --once (also when the output is not a terminal, e.g. piped to a file).
     * Set NO_COLOR=1 for plain characters.
     */
    private static int watchCommand(Args args, Path runsDir) throws InterruptedException {
        String runId = args.positionals().isEmpty() ? null : args.positional(0, "run id");
        if (runId != null && !RunView.listRunIds(runsDir).contains(runId)) {
            System.err.println("No run '" + runId + "' in " + runsDir + ". See `purrsist status`.");
            return ERROR;
        }
        boolean live = !args.flag("once") && System.console() != null;
        boolean color = System.getenv("NO_COLOR") == null;
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        TerminalView view = new TerminalView(color);
        if (live) {
            out.print("\u001b[?25l\u001b[2J"); // hide the cursor, clear the screen
            Runtime.getRuntime().addShutdownHook(new Thread(() -> out.print("\u001b[0m\u001b[?25h\n")));
        }
        do {
            String screen;
            if (runId == null) {
                List<ObjectNode> runs = new ArrayList<>();
                RunView.listRunIds(runsDir).forEach(id -> runs.add(RunView.summary(new RunPaths(runsDir, id))));
                screen = view.list(runs);
            } else {
                RunPaths paths = new RunPaths(runsDir, runId);
                screen = view.run(RunView.summary(paths), RunView.events(paths, 0), 8);
            }
            if (live) {
                // Home the cursor and overwrite in place: no flicker. \u001b[K clears each line's tail.
                out.print("\u001b[H" + screen.replace("\n", "\u001b[K\n") + "\u001b[J"
                        + "\n Updated " + RunView.formatTime(System.currentTimeMillis()) + " · Ctrl+C to quit\u001b[K");
                Thread.sleep(1000);
            } else {
                out.print(screen);
            }
        } while (live);
        return OK;
    }

    /**
     * Starts each MCP server in the job and lists its tools, so you can write the
     * allow-list. The server's own hints are shown, but only as hints: the job file decides.
     */
    private static int toolsCommand(Args args) throws InterruptedException {
        JobSpec job = JobLoader.load(Path.of(args.positional(0, "job file")));
        JsonNode mcp = job.tools().get("mcp");
        if (mcp == null) {
            System.out.println("This job has no MCP servers. Built-in tools: " + job.tools().keySet());
            return OK;
        }
        Path scratch;
        try {
            scratch = Files.createTempDirectory("purrsist-tools");
        } catch (IOException e) {
            throw new UncheckedIOException("Could not create a temporary folder", e);
        }
        int status = OK;
        for (Iterator<Map.Entry<String, JsonNode>> it = mcp.path("servers").fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            McpServerConfig config = McpServerConfig.from(entry.getKey(), entry.getValue());
            try (McpConnection connection = new McpConnection(config, job.baseDir(), ChildEnv.secretsOf(job))) {
                connection.attach(scratch);
                List<JsonNode> offered = connection.tools();
                System.out.println(config.name() + " (MCP " + connection.protocolVersion() + "): "
                        + offered.size() + " tool(s)");
                for (JsonNode t : offered) {
                    String name = t.path("name").asText();
                    JsonNode hints = t.path("annotations");
                    String mark = config.tools().contains(name)
                            ? (config.isSafeToRepeat(name) ? "allowed, safe to repeat" : "allowed, asks before repeating")
                            : "not allowed";
                    System.out.printf("  %-28s %-32s %s%s%n", config.exposedName(name), mark,
                            Text.shorten(t.path("description").asText(""), 60),
                            hints.path("readOnlyHint").asBoolean(false) ? "  [server says: read-only]" : "");
                }
                for (String wanted : config.tools()) {
                    if (offered.stream().noneMatch(t -> wanted.equals(t.path("name").asText()))) {
                        System.out.println("  ! '" + wanted + "' is in the job's allow-list but the server does not offer it");
                        status = ERROR;
                    }
                }
            } catch (McpException e) {
                System.err.println(config.name() + ": " + e.getMessage());
                status = ERROR;
            }
        }
        return status;
    }


    private static int approveCommand(Args args, Path runsDir) {
        RunPaths paths = new RunPaths(runsDir, args.positional(0, "run id"));
        JsonNode pending = RunView.summary(paths).path("pendingApprovals");
        String key = args.positionalOrNull(1);
        if (key == null) {
            if (pending.size() != 1) {
                System.err.println(pending.isEmpty() ? "Nothing is waiting for approval."
                        : "Several steps are waiting; name one: " + pending);
                return ERROR;
            }
            key = pending.get(0).path("key").asText();
        }
        boolean approve = !args.flag("deny");
        Approvals.record(paths.approvals(), key, approve, "cli");
        String otherwise = "sdk".equals(RunView.summary(paths).path("source").asText())
                ? "run your script again" : "run: purrsist resume " + paths.runId();
        System.out.println((approve ? "Approved " : "Denied ") + key + ". A running worker picks this up; otherwise "
                + otherwise);
        return OK;
    }

    private static int cancelCommand(Args args, Path runsDir) {
        RunPaths paths = new RunPaths(runsDir, args.positional(0, "run id"));
        if (!Files.exists(paths.wal())) {
            System.err.println("No run named " + paths.runId());
            return ERROR;
        }
        if (RunState.fold(StepLog.readOnly(paths.wal())).finished()) {
            System.err.println("Run " + paths.runId() + " has already finished.");
            return ERROR;
        }
        Control.requestCancel(paths.control(), "cli", args.option("reason", "Cancelled from the command line"));
        System.out.println("Cancel requested. A running worker stops before its next step"
                + " (a running script is stopped too); otherwise it takes effect on the next resume.");
        return OK;
    }

    private static int serveCommand(Args args, Path runsDir) throws InterruptedException {
        // Inside WSL, Windows browsers often cannot reach a server that only listens on
        // Linux's 127.0.0.1, so there the default is every address (the token still guards it).
        boolean wsl = runningInWsl();
        String host = args.option("host", wsl ? EVERY_ADDRESS : LOOPBACK);
        String chosenPort = args.option("port", null);
        int port = chosenPort != null ? Integer.parseInt(chosenPort) : DEFAULT_PORT;
        if (new java.net.InetSocketAddress(host, port).isUnresolved()) {
            System.err.println("'" + host + "' is not an address this computer has. Use " + LOOPBACK
                    + " (only this computer) or " + EVERY_ADDRESS + " (every network address).");
            return USAGE;
        }
        try {
            // PURRSIST_TOKEN keeps the same link across restarts, e.g. for a bookmark on your phone.
            // A port you chose is used or fails; the default moves on to the next free one.
            int tries = chosenPort != null ? 1 : PORT_TRIES;
            DashboardServer server = openDashboard(runsDir, host, port, tries, System.getenv("PURRSIST_TOKEN"));
            server.start();
            String path = ":" + server.port() + "/?token=" + server.token();
            boolean everyAddress = host.equals(EVERY_ADDRESS);
            System.out.println("Dashboard: http://" + (everyAddress ? "localhost" : host) + path);
            if (everyAddress) {
                lanAddresses().forEach(ip -> System.out.println("Phone on the same Wi-Fi: http://" + ip + path));
                if (wsl) {
                    System.out.println("(WSL: a phone can reach this only with mirrored networking. "
                            + "See \"Open it on your phone\" in the README.)");
                }
                System.out.println("Anyone on your network with this link can approve steps: keep it private.");
            }
            System.out.println("Press Ctrl+C to stop.");
            Thread.currentThread().join();
            return OK;
        } catch (IllegalArgumentException e) {
            System.err.println("PURRSIST_TOKEN: " + e.getMessage());
            return USAGE;
        } catch (IOException e) {
            System.err.println("Could not start dashboard on " + host + ":" + port + ": " + e.getMessage()
                    + (chosenPort != null ? ". Pick another --port, or leave it out to use a free one." : ""));
            return ERROR;
        }
    }

    /** Opens the dashboard on the first free port in [port, port + tries). */
    static DashboardServer openDashboard(Path runsDir, String host, int port, int tries, String token)
            throws IOException {
        for (int i = 0; ; i++) {
            try {
                return new DashboardServer(runsDir, host, port + i, token);
            } catch (java.net.BindException busy) {
                if (i == tries - 1) {
                    throw new java.net.BindException("ports " + port + " to " + (port + i) + " are all in use");
                }
            }
        }
    }

    /** This computer's addresses on the local network (192.168.x.x and similar), for the phone link. */
    private static List<String> lanAddresses() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) {
                    continue;
                }
                for (InetAddress address : Collections.list(nic.getInetAddresses())) {
                    if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
                        out.add(address.getHostAddress());
                    }
                }
            }
        } catch (SocketException e) {
            System.err.println("(Could not list network addresses: " + e.getMessage() + ")");
        }
        return out;
    }

    static boolean runningInWsl() {
        if (System.getenv("WSL_DISTRO_NAME") != null) {
            return true;
        }
        try {
            return isWsl(Files.readString(Path.of("/proc/version")));
        } catch (IOException | RuntimeException e) {
            return false; // not Linux, or /proc is not readable: certainly not WSL
        }
    }

    /** WSL kernels say "microsoft" in /proc/version, e.g. "...-microsoft-standard-WSL2". */
    static boolean isWsl(String procVersion) {
        return procVersion.toLowerCase(Locale.ROOT).contains("microsoft");
    }

    /** Minimal argument parsing: positionals, --flag, and --option value. */
    public record Args(String command, List<String> positionals, Map<String, String> options) {

        private static final List<String> VALUED = List.of("runs-dir", "run-id", "host", "port",
                "trials", "kills", "out", "work", "seed", "records", "reason");

        static Args parse(String[] argv) {
            List<String> positionals = new ArrayList<>();
            Map<String, String> options = new HashMap<>();
            for (int i = 1; i < argv.length; i++) {
                String a = argv[i];
                if (a.startsWith("--")) {
                    String name = a.substring(2);
                    if (VALUED.contains(name)) {
                        if (i + 1 >= argv.length) {
                            throw new IllegalArgumentException("--" + name + " needs a value");
                        }
                        options.put(name, argv[++i]);
                    } else {
                        options.put(name, "true");
                    }
                } else {
                    positionals.add(a);
                }
            }
            return new Args(argv[0], positionals, options);
        }

        public String option(String name, String fallback) {
            return options.getOrDefault(name, fallback);
        }

        public boolean flag(String name) {
            return options.containsKey(name);
        }

        public String positional(int index, String what) {
            if (index >= positionals.size()) {
                throw new IllegalArgumentException("Missing " + what);
            }
            return positionals.get(index);
        }

        public String positionalOrNull(int index) {
            return index < positionals.size() ? positionals.get(index) : null;
        }
    }
}
