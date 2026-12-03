// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.web;

import com.fasterxml.jackson.databind.JsonNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.runtime.AgentRuntime;
import dev.amritap.purrsist.internal.runtime.Approvals;
import dev.amritap.purrsist.internal.runtime.Control;
import dev.amritap.purrsist.internal.runtime.RunPaths;
import dev.amritap.purrsist.job.JobLoader;
import dev.amritap.purrsist.llm.LlmFactory;
import dev.amritap.purrsist.testing.SdkRunFixture;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Talks to a real dashboard over HTTP. */
public class DashboardServerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private DashboardServer server;
    private final HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();

    @Before
    public void startWithOneFinishedRun() throws Exception {
        boolean python;
        try {
            python = new ProcessBuilder("python3", "--version").start().waitFor() == 0;
        } catch (java.io.IOException e) {
            python = false;
        }
        Assume.assumeTrue("python3 is needed", python);

        Path ws = tmp.getRoot().toPath();
        Files.copy(Path.of("examples/sweep/toy_train.py"), ws.resolve("toy_train.py"));
        Files.copy(Path.of("examples/sweep/toy-sweep.yaml"), ws.resolve("job.yaml"));
        RunPaths paths = new RunPaths(ws.resolve("runs"), "done");
        AgentRuntime.create(paths, JobLoader.load(ws.resolve("job.yaml")));
        Approvals.record(paths.approvals(), "done:2:0", true, "test");
        AgentRuntime.execute(paths, LlmFactory::create, new AgentRuntime.Options(true, e -> { }, ms -> { }));

        server = new DashboardServer(ws.resolve("runs"), "127.0.0.1", 0);
        server.start();
    }

    @After
    public void stop() {
        if (server != null) {
            server.stop();
        }
    }

    private HttpResponse<String> call(String method, String path, boolean withToken) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (withToken) {
            request.header("X-Purrsist-Token", server.token());
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    public void apiNeedsTheToken() throws Exception {
        assertEquals(401, call("GET", "/api/runs", false).statusCode());
        HttpResponse<String> runs = call("GET", "/api/runs", true);
        assertEquals(200, runs.statusCode());
        assertEquals("COMPLETED", Json.parse(runs.body()).path(0).path("status").asText());
    }

    @Test
    public void servesReportAndResults() throws Exception {
        JsonNode report = Json.parse(call("GET", "/api/runs/done/report", true).body());
        assertTrue(report.path("markdown").asText().startsWith("# Learning-rate sweep"));
        JsonNode results = Json.parse(call("GET", "/api/runs/done/results", true).body());
        assertEquals(10, results.path("rows").size());
        assertEquals(2, results.path("failures").size());
    }

    @Test
    public void refusesActionsOnFinishedRunsAndPathTricks() throws Exception {
        assertEquals(409, call("POST", "/api/runs/done/cancel", true).statusCode());
        assertEquals(409, call("POST", "/api/runs/done/resume", true).statusCode());
        assertEquals(400, call("GET", "/api/runs/..%2F..%2Fetc", true).statusCode());
        assertEquals(404, call("GET", "/api/runs/nope", true).statusCode());
    }

    @Test
    public void sdkRunsAreShownCanBeApprovedAndCancelledButNotResumedHere() throws Exception {
        RunPaths paths = SdkRunFixture.waitingForApproval(new RunPaths(tmp.getRoot().toPath().resolve("runs"), "sdk-run"));
        JsonNode run = Json.parse(call("GET", "/api/runs/sdk-run", true).body());
        assertEquals("sdk", run.path("source").asText());
        assertEquals("lr-sweep", run.path("job").asText());
        HttpResponse<String> resume = call("POST", "/api/runs/sdk-run/resume", true);
        assertEquals(409, resume.statusCode());
        assertTrue(resume.body().contains("run the script again"));
        String key = SdkRunFixture.key(paths, 1);
        assertEquals(200, call("POST", "/api/runs/sdk-run/approvals/" + key + "?decision=approve", true).statusCode());
        assertEquals(Optional.of(true), Approvals.find(paths.approvals(), key));
        assertEquals(200, call("POST", "/api/runs/sdk-run/cancel", true).statusCode());
        assertTrue(Control.cancelRequest(paths.control()).isPresent());
    }

    @Test
    public void servesBundledFontsButNothingElseFromResources() throws Exception {
        HttpResponse<String> font = call("GET", "/fonts/press-start-2p.woff2", false);
        assertEquals(200, font.statusCode());
        assertEquals("font/woff2", font.headers().firstValue("Content-Type").orElse(""));
        assertEquals(404, call("GET", "/fonts/LICENSE-vt323.txt", false).statusCode());
        assertEquals(404, call("GET", "/fonts/../app.js", false).statusCode());
        HttpResponse<String> sprites = call("GET", "/sprites.json", false);
        assertEquals(200, sprites.statusCode());
        assertTrue("one sprite per pose and weight", sprites.body().contains("\"sit-2\""));
    }

    @Test
    public void pageIsServedWithStrictSecurityHeaders() throws Exception {
        HttpResponse<String> page = call("GET", "/", false);
        assertEquals(200, page.statusCode());
        String csp = page.headers().firstValue("Content-Security-Policy").orElse("");
        assertTrue(csp.contains("script-src 'self'"));
        assertTrue("cannot be framed (clickjacking)", csp.contains("frame-ancestors 'none'"));
        assertEquals("DENY", page.headers().firstValue("X-Frame-Options").orElse(""));
        assertEquals("the token in the address never leaks as a Referer",
                "no-referrer", page.headers().firstValue("Referrer-Policy").orElse(""));
        HttpResponse<String> api = call("GET", "/api/runs", true);
        assertEquals("no-store", api.headers().firstValue("Cache-Control").orElse(""));
        assertEquals("no-referrer", api.headers().firstValue("Referrer-Policy").orElse(""));
    }

    @Test
    public void aChosenTokenMustBeLongEnough() throws Exception {
        try {
            new DashboardServer(tmp.getRoot().toPath(), "127.0.0.1", 0, "short");
            org.junit.Assert.fail("expected a rejected token");
        } catch (IllegalArgumentException expected) {
            // too short to be safe
        }
        DashboardServer fixed = new DashboardServer(tmp.getRoot().toPath(), "127.0.0.1", 0, "my-phone-bookmark-token-1");
        assertEquals("my-phone-bookmark-token-1", fixed.token());
        fixed.stop();
    }
}
