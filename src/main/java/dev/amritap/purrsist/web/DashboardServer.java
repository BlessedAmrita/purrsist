// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.WorkerProcess;
import dev.amritap.purrsist.internal.runtime.Approvals;
import dev.amritap.purrsist.internal.runtime.Control;
import dev.amritap.purrsist.internal.runtime.RunPaths;
import dev.amritap.purrsist.internal.runtime.RunView;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * The dashboard: one HTML page plus a small JSON API, served by the JDK's
 * built-in HTTP server (no web framework needed for five routes).
 *
 * It is a separate process from the worker on purpose: if the worker crashes,
 * the screen you use to watch it keeps working.
 *
 * It only READS run logs. The only thing it writes is approvals.jsonl, never the
 * log itself (one writer per file).
 *
 * Security:
 *  - binds to 127.0.0.1 by default, so only this computer can reach it;
 *  - every API call needs a random token printed at startup. Without it, anyone
 *    on the same Wi-Fi could press "Approve" if you used --host 0.0.0.0;
 *  - the page inserts all text with textContent, never innerHTML, because tool
 *    arguments come from an LLM and must be treated as untrusted.
 */
public final class DashboardServer {

    /** Only these exact font file names are served; nothing else under the resources folder. */
    private static final Pattern FONT = Pattern.compile("/fonts/[a-z0-9-]+\\.woff2");

    private final Path runsDir;
    private final String token;
    private final HttpServer server;

    /** Allowed shape for a token you choose yourself: long enough not to be guessed. */
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{16,128}");

    /** A new random token every start. */
    public DashboardServer(Path runsDir, String host, int port) throws IOException {
        this(runsDir, host, port, null);
    }

    /**
     * @param fixedToken a token to reuse across restarts (so a bookmark on your phone keeps
     *                   working), or null for a fresh random one
     */
    public DashboardServer(Path runsDir, String host, int port, String fixedToken) throws IOException {
        if (fixedToken != null && !TOKEN.matcher(fixedToken).matches()) {
            throw new IllegalArgumentException("A chosen token needs 16 to 128 letters, digits, '-' or '_'");
        }
        this.runsDir = runsDir;
        this.token = fixedToken != null ? fixedToken : randomToken();
        this.server = HttpServer.create(new InetSocketAddress(host, port), 0);
        this.server.createContext("/", this::handle);
        this.server.setExecutor(Executors.newFixedThreadPool(4));
    }

    public void start() {
        server.start();
    }

    public void stop() {
        server.stop(0);
    }

    public String token() {
        return token;
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            switch (path) {
                case "/", "/index.html" -> asset(ex, "index.html", "text/html; charset=utf-8");
                case "/app.js" -> asset(ex, "app.js", "text/javascript; charset=utf-8");
                case "/app.css" -> asset(ex, "app.css", "text/css; charset=utf-8");
                case "/sprites.json" -> asset(ex, "sprites.json", "application/json; charset=utf-8");
                case "/favicon.svg" -> asset(ex, "favicon.svg", "image/svg+xml");
                case "/favicon.ico" -> {
                    ex.sendResponseHeaders(204, -1);
                }
                default -> {
                    if (FONT.matcher(path).matches()) {
                        // Pixel fonts are bundled (OFL-licensed), never loaded from the internet:
                        // the page's security policy only allows its own origin.
                        asset(ex, path.substring(1), "font/woff2");
                    } else if (!path.startsWith("/api/")) {
                        send(ex, 404, error("Not found"));
                    } else if (!authorised(ex)) {
                        send(ex, 401, error("Missing or wrong token. Use the link printed by `purrsist serve`."));
                    } else {
                        api(ex, method, path.substring("/api/".length()));
                    }
                }
            }
        } catch (IllegalArgumentException e) {
            send(ex, 400, error(e.getMessage()));
        } catch (RuntimeException e) {
            // Reported to the caller AND printed; never silently dropped.
            System.err.println("[dashboard] " + e);
            send(ex, 500, error("Server error: " + e.getMessage()));
        } finally {
            ex.close();
        }
    }

    private void api(HttpExchange ex, String method, String rest) throws IOException {
        String[] parts = rest.split("/");
        if (parts.length == 1 && parts[0].equals("runs") && method.equals("GET")) {
            ArrayNode runs = Json.array();
            for (String id : RunView.listRunIds(runsDir)) {
                runs.add(RunView.summary(new RunPaths(runsDir, id)));
            }
            send(ex, 200, runs);
            return;
        }
        if (parts.length >= 2 && parts[0].equals("runs")) {
            RunPaths paths = new RunPaths(runsDir, parts[1]);
            if (!Files.exists(paths.wal())) {
                send(ex, 404, error("No run named " + parts[1]));
                return;
            }
            if (parts.length == 2 && method.equals("GET")) {
                send(ex, 200, RunView.summary(paths));
                return;
            }
            if (parts.length == 3 && parts[2].equals("report") && method.equals("GET")) {
                Optional<ObjectNode> report = RunView.report(paths);
                if (report.isPresent()) {
                    send(ex, 200, report.get());
                } else {
                    send(ex, 404, error("This run has not published a report"));
                }
                return;
            }
            if (parts.length == 3 && parts[2].equals("results") && method.equals("GET")) {
                send(ex, 200, RunView.results(paths));
                return;
            }
            if (parts.length == 3 && parts[2].equals("cancel") && method.equals("POST")) {
                cancel(ex, paths);
                return;
            }
            if (parts.length == 3 && parts[2].equals("resume") && method.equals("POST")) {
                resume(ex, paths);
                return;
            }
            if (parts.length == 3 && parts[2].equals("events") && method.equals("GET")) {
                long after = Long.parseLong(query(ex).getOrDefault("after", "0"));
                send(ex, 200, RunView.events(paths, after));
                return;
            }
            if (parts.length == 4 && parts[2].equals("approvals") && method.equals("POST")) {
                decide(ex, paths, URLDecoder.decode(parts[3], StandardCharsets.UTF_8));
                return;
            }
        }
        send(ex, 404, error("Unknown API route"));
    }

    private void cancel(HttpExchange ex, RunPaths paths) throws IOException {
        ObjectNode summary = RunView.summary(paths);
        // Checked by status, not "resumable": an SDK run is never resumable from here, yet can be cancelled.
        if (Set.of("COMPLETED", "FAILED", "CANCELLED").contains(summary.path("status").asText())) {
            send(ex, 409, error("This run has already finished"));
            return;
        }
        if (summary.path("cancelRequested").asBoolean()) {
            send(ex, 409, error("Cancel already requested"));
            return;
        }
        Control.requestCancel(paths.control(), "dashboard", "Cancelled from the dashboard");
        send(ex, 200, Json.object().put("recorded", "cancel"));
    }

    /**
     * Starts a worker process for a stopped run, e.g. after the laptop woke from sleep.
     * Only for runs that are unfinished and not already being worked on. The worker
     * inherits this server's environment (so GEMINI_API_KEY must be set here too).
     */
    private void resume(HttpExchange ex, RunPaths paths) throws IOException {
        ObjectNode summary = RunView.summary(paths);
        if (summary.path("active").asBoolean()) {
            send(ex, 409, error("A worker is already running this run"));
            return;
        }
        if ("sdk".equals(summary.path("source").asText())) {
            send(ex, 409, error("This run belongs to a script using the Python SDK: run the script again to continue it"));
            return;
        }
        if (!summary.path("resumable").asBoolean()) {
            send(ex, 409, error("This run has already finished"));
            return;
        }
        WorkerProcess.start(List.of("resume", paths.runId(), "--runs-dir", runsDir.toString()),
                paths.workerLog(), Map.of());
        send(ex, 202, Json.object().put("started", "resume"));
    }

    private void decide(HttpExchange ex, RunPaths paths, String key) throws IOException {
        String decision = query(ex).getOrDefault("decision", "");
        if (!decision.equals("approve") && !decision.equals("deny")) {
            throw new IllegalArgumentException("decision must be approve or deny");
        }
        boolean pending = false;
        for (JsonNode p : RunView.summary(paths).path("pendingApprovals")) {
            pending |= key.equals(p.path("key").asText());
        }
        if (!pending) {
            send(ex, 409, error("Nothing is waiting for approval under key " + key));
            return;
        }
        if (Approvals.find(paths.approvals(), key).isPresent()) {
            send(ex, 409, error("Already decided; the worker will pick it up"));
            return;
        }
        Approvals.record(paths.approvals(), key, decision.equals("approve"), "dashboard");
        send(ex, 200, Json.object().put("recorded", decision));
    }

    private boolean authorised(HttpExchange ex) {
        String given = ex.getRequestHeaders().getFirst("X-Purrsist-Token");
        if (given == null) {
            given = query(ex).get("token");
        }
        // Constant-time comparison so the token cannot be guessed from response timing.
        return given != null && MessageDigest.isEqual(
                given.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, String> query(HttpExchange ex) {
        Map<String, String> params = new HashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null) {
            return params;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                params.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return params;
    }

    private static void asset(HttpExchange ex, String name, String type) throws IOException {
        try (InputStream in = DashboardServer.class.getResourceAsStream("/web/" + name)) {
            if (in == null) {
                send(ex, 404, error("Missing asset " + name));
                return;
            }
            byte[] body = in.readAllBytes();
            ex.getResponseHeaders().set("Content-Type", type);
            securityHeaders(ex);
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        }
    }

    private static void send(HttpExchange ex, int status, JsonNode body) throws IOException {
        byte[] bytes = Json.compact(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        securityHeaders(ex);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    /**
     * Sent with every response:
     *  - CSP: only this server's own scripts, styles and fonts; no inline code; the page
     *    cannot be shown inside another site's frame (so no one can trick you into
     *    clicking Approve on it);
     *  - no Referer, because the page address holds the token;
     *  - nosniff, so the browser never guesses a file's type.
     */
    private static void securityHeaders(HttpExchange ex) {
        ex.getResponseHeaders().set("Content-Security-Policy", "default-src 'self'; script-src 'self'; "
                + "style-src 'self'; object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'");
        ex.getResponseHeaders().set("X-Frame-Options", "DENY");
        ex.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
    }

    private static String randomToken() {
        byte[] random = new byte[16]; // 128 bits
        new SecureRandom().nextBytes(random);
        return HexFormat.of().formatHex(random);
    }

    private static ObjectNode error(String message) {
        return Json.object().put("error", message);
    }
}
