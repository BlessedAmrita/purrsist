// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.tools.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.ChildEnv;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.Version;
import dev.amritap.purrsist.internal.runtime.OrphanReaper;
import dev.amritap.purrsist.tools.mcp.McpException.Kind;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * A client for one MCP server, over the stdio transport.
 *
 * MCP (Model Context Protocol) is JSON-RPC 2.0: each message is one JSON object on
 * one line. We start the server as a child process, write requests to its stdin
 * and read answers from its stdout. Its stderr goes to a log file, because the
 * spec allows servers to print anything there.
 *
 * Lifecycle: initialize (agree on a protocol version) → notifications/initialized
 * → tools/list → tools/call as often as needed → close stdin and stop the process.
 *
 * The server is started lazily, the first time it is needed, and once per worker
 * process. Its PID is recorded like a script's, so a resumed worker stops an MCP
 * server left behind by a crashed one.
 */
public final class McpConnection implements AutoCloseable {

    /** The protocol version we ask for. The server may answer with an older one it supports. */
    static final String PROTOCOL_VERSION = "2025-06-18";

    /**
     * Where the idempotency key goes in a tools/call request. "_meta" is MCP's place for
     * extra data; keys are prefixed with a reverse domain so they cannot clash.
     * Servers that ignore it lose nothing; servers that honour it become safe to repeat.
     */
    public static final String IDEMPOTENCY_META = "dev.amritap.purrsist/idempotencyKey";

    private static final Duration HANDSHAKE_TIMEOUT = Duration.ofSeconds(30);

    private final McpServerConfig config;
    private final Path baseDir;
    private final Set<String> hiddenEnv;
    private volatile Path runDir;
    private final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final AtomicLong nextId = new AtomicLong(1);
    private final Object writeLock = new Object();

    private volatile Process process;
    private OutputStream stdin;
    private volatile String deathReason;
    private List<JsonNode> tools;
    private String serverVersion;

    /** @param hiddenEnv environment variables the server must not see (Purrsist's LLM key) */
    public McpConnection(McpServerConfig config, Path baseDir, Set<String> hiddenEnv) {
        this.config = config;
        this.baseDir = baseDir;
        this.hiddenEnv = Set.copyOf(hiddenEnv);
    }

    /** Where to keep the server's stderr log and PID record. Set by the runtime before use. */
    public void attach(Path runDir) {
        this.runDir = runDir;
    }

    public McpServerConfig config() {
        return config;
    }

    /** The protocol version the server agreed to, once started. */
    public synchronized String protocolVersion() {
        return serverVersion;
    }

    /** The tools the server offers (all of them, before the job's allow-list is applied). */
    public synchronized List<JsonNode> tools() throws McpException, InterruptedException {
        ensureStarted();
        return tools;
    }

    /**
     * Calls one tool. Returns the MCP result object ({content, isError, structuredContent}).
     *
     * @param cancelled checked every 250 ms; when true we tell the server to stop and give up
     */
    public JsonNode callTool(String tool, JsonNode arguments, String idempotencyKey, Duration timeout,
                             BooleanSupplier cancelled) throws McpException, InterruptedException {
        ensureStarted();
        ObjectNode params = Json.object();
        params.put("name", tool);
        params.set("arguments", arguments == null || arguments.isNull() ? Json.object() : arguments);
        params.putObject("_meta").put(IDEMPOTENCY_META, idempotencyKey);
        return request("tools/call", params, timeout, cancelled);
    }

    // ------------------------------------------------------------------ lifecycle

    private synchronized void ensureStarted() throws McpException, InterruptedException {
        if (process != null && process.isAlive() && deathReason == null) {
            return;
        }
        if (process != null) {
            // It was running and died: start a fresh one rather than failing every later call.
            stopProcess();
        }
        if (runDir == null) {
            throw new IllegalStateException("McpConnection used before attach(runDir)");
        }
        deathReason = null;
        try {
            Files.createDirectories(runDir);
            ProcessBuilder builder = ChildEnv.forTool(new ProcessBuilder(config.command()), hiddenEnv)
                    .directory(baseDir.toFile())
                    .redirectError(ProcessBuilder.Redirect.appendTo(
                            runDir.resolve("mcp-" + config.name() + ".log").toFile()));
            process = builder.start();
        } catch (IOException e) {
            throw new McpException(Kind.NOT_SENT, "Could not start MCP server '" + config.name()
                    + "' with " + config.command() + ": " + e.getMessage(), e);
        }
        OrphanReaper.record(runDir.resolve("children.jsonl"), "mcp:" + config.name(), process.toHandle());
        stdin = process.getOutputStream();
        Thread reader = new Thread(this::readLoop, "mcp-" + config.name() + "-reader");
        reader.setDaemon(true);
        reader.start();

        try {
            ObjectNode init = Json.object();
            init.put("protocolVersion", PROTOCOL_VERSION);
            init.putObject("capabilities");
            init.putObject("clientInfo").put("name", "purrsist").put("version", Version.current());
            JsonNode result = request("initialize", init, HANDSHAKE_TIMEOUT, () -> false);
            serverVersion = result.path("protocolVersion").asText("?");
            notifyServer("notifications/initialized", Json.object());
            tools = listAllTools();
        } catch (McpException e) {
            stopProcess();
            // Nothing was called yet, so whatever went wrong, no tool ran.
            throw new McpException(Kind.NOT_SENT, "MCP server '" + config.name()
                    + "' failed during startup: " + e.getMessage(), e);
        }
    }

    /** tools/list is paginated: keep asking while the server returns a nextCursor. */
    private List<JsonNode> listAllTools() throws McpException, InterruptedException {
        List<JsonNode> all = new ArrayList<>();
        String cursor = null;
        do {
            ObjectNode params = Json.object();
            if (cursor != null) {
                params.put("cursor", cursor);
            }
            JsonNode page = request("tools/list", params, HANDSHAKE_TIMEOUT, () -> false);
            page.path("tools").forEach(all::add);
            cursor = page.hasNonNull("nextCursor") ? page.get("nextCursor").asText() : null;
        } while (cursor != null && !cursor.isEmpty());
        return List.copyOf(all);
    }

    @Override
    public synchronized void close() {
        stopProcess();
    }

    private void stopProcess() {
        if (process == null) {
            return;
        }
        try {
            stdin.close(); // the polite way to ask a stdio server to exit
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                OrphanReaper.stopTree(process.toHandle());
            }
        } catch (IOException e) {
            OrphanReaper.stopTree(process.toHandle());
        } catch (InterruptedException e) {
            OrphanReaper.stopTree(process.toHandle());
            Thread.currentThread().interrupt();
        }
        failAll("MCP server '" + config.name() + "' was stopped");
        process = null;
    }

    // ------------------------------------------------------------------ JSON-RPC

    private JsonNode request(String method, ObjectNode params, Duration timeout, BooleanSupplier cancelled)
            throws McpException, InterruptedException {
        long id = nextId.getAndIncrement();
        CompletableFuture<JsonNode> answer = new CompletableFuture<>();
        pending.put(id, answer);
        ObjectNode message = Json.object();
        message.put("jsonrpc", "2.0");
        message.put("id", id);
        message.put("method", method);
        message.set("params", params);
        try {
            write(message);
        } catch (IOException e) {
            pending.remove(id);
            throw new McpException(Kind.NOT_SENT, "Could not send " + method + ": " + e.getMessage(), e);
        }

        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            while (true) {
                if (cancelled.getAsBoolean()) {
                    cancelOnServer(id, "The run was cancelled");
                    throw new McpException(Kind.CANCELLED, method + " cancelled");
                }
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    cancelOnServer(id, "Timed out after " + timeout.toSeconds() + " s");
                    throw new McpException(Kind.TIMED_OUT, method + " got no answer within "
                            + timeout.toSeconds() + " s");
                }
                try {
                    JsonNode response = answer.get(Math.min(left, TimeUnit.MILLISECONDS.toNanos(250)),
                            TimeUnit.NANOSECONDS);
                    if (response.has("error")) {
                        JsonNode error = response.get("error");
                        throw new McpException(Kind.REJECTED, method + " was rejected: "
                                + error.path("message").asText("unknown error")
                                + " (code " + error.path("code").asInt() + ")");
                    }
                    return response.path("result");
                } catch (TimeoutException ignoredSlice) {
                    // keep waiting; re-check cancel and the deadline
                } catch (ExecutionException e) {
                    throw new McpException(Kind.CONNECTION_LOST, e.getCause().getMessage(), e.getCause());
                }
            }
        } finally {
            pending.remove(id);
        }
    }

    private void notifyServer(String method, ObjectNode params) throws McpException {
        ObjectNode message = Json.object();
        message.put("jsonrpc", "2.0");
        message.put("method", method);
        message.set("params", params);
        try {
            write(message);
        } catch (IOException e) {
            throw new McpException(Kind.NOT_SENT, "Could not send " + method + ": " + e.getMessage(), e);
        }
    }

    /** Best effort: tell the server we no longer want the answer. It may already be done. */
    private void cancelOnServer(long id, String reason) {
        try {
            notifyServer("notifications/cancelled", Json.object().put("requestId", id).put("reason", reason));
        } catch (McpException ignored) {
            // The server is gone; there is nothing left to cancel.
        }
    }

    private void write(ObjectNode message) throws IOException {
        byte[] line = (Json.compact(message) + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (writeLock) {
            stdin.write(line);
            stdin.flush();
        }
    }

    /** Runs on its own thread: reads one JSON message per line and routes it. */
    private void readLoop() {
        Process mine = process;
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(mine.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode message;
                try {
                    message = Json.parse(line.getBytes(StandardCharsets.UTF_8));
                } catch (IllegalArgumentException e) {
                    // stdout is reserved for protocol messages; anything else is a server bug.
                    died(mine, "MCP server '" + config.name() + "' wrote a line that is not JSON: "
                            + line.substring(0, Math.min(120, line.length())));
                    return;
                }
                route(message);
            }
            died(mine, "MCP server '" + config.name() + "' closed its output");
        } catch (IOException e) {
            died(mine, "Lost MCP server '" + config.name() + "': " + e.getMessage());
        }
    }

    /** Only the reader of the CURRENT process may fail calls; an old one may still be winding down. */
    private void died(Process which, String reason) {
        if (which == process) {
            if (deathReason == null) {
                deathReason = reason;
            }
            failAll(deathReason);
        }
    }

    private void route(JsonNode message) throws IOException {
        boolean isRequest = message.has("method") && message.has("id");
        if (isRequest) {
            // The server asks us something. We only answer ping; we offer no other capability.
            ObjectNode reply = Json.object();
            reply.put("jsonrpc", "2.0");
            reply.set("id", message.get("id"));
            if ("ping".equals(message.path("method").asText())) {
                reply.putObject("result");
            } else {
                reply.putObject("error").put("code", -32601).put("message", "Method not supported by Purrsist");
            }
            write(reply);
            return;
        }
        if (message.has("id") && message.get("id").canConvertToLong()) {
            CompletableFuture<JsonNode> waiting = pending.get(message.get("id").asLong());
            if (waiting != null) {
                waiting.complete(message);
            }
        }
        // Notifications (logging, progress, list_changed) are ignored.
    }

    private void failAll(String reason) {
        IOException cause = new IOException(reason);
        pending.values().forEach(f -> f.completeExceptionally(cause));
    }
}
