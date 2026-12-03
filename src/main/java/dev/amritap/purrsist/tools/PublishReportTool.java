// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.AtomicFiles;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.log.JsonlFile;
import dev.amritap.purrsist.spi.Tool;
import dev.amritap.purrsist.spi.ToolContext;
import dev.amritap.purrsist.spi.ToolResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Publishes the final report: writes it to the output folder and records it in
 * published.jsonl, the "outside world" purrsist.
 *
 * This is the side effect that must never happen twice. Imagine it posts to a
 * team channel: a duplicate is visible and embarrassing. So:
 *  1. If published.jsonl already has this idempotency key, do nothing and report reused.
 *  2. Otherwise write the report file (atomically; rewriting identical content is harmless),
 *  3. then append its line to published.jsonl. Only this append counts as "published".
 *
 * A crash between 2 and 3 just means the file is rewritten on retry. A crash
 * after 3 is caught by check 1. Either way, exactly one purrsist entry.
 */
public final class PublishReportTool implements Tool {

    private final String outputDir;

    public PublishReportTool(JsonNode config) {
        this.outputDir = config.path("outputDir").asText();
    }

    @Override
    public String name() {
        return "publish_report";
    }

    @Override
    public String description() {
        return "Publishes the final Markdown report for this run. Call once, at the end.";
    }

    @Override
    public JsonNode argsSchema() {
        ObjectNode schema = Json.object();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("title").put("type", "string");
        props.putObject("markdown").put("type", "string").put("description", "Report body in Markdown");
        schema.putArray("required").add("title").add("markdown");
        return schema;
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String title = args.path("title").asText("").strip();
        String markdown = args.path("markdown").asText("");
        if (title.isEmpty() || markdown.isBlank()) {
            return ToolResult.failed("Both 'title' and 'markdown' are required", false);
        }
        Path dir = ctx.baseDir().resolve(outputDir).normalize();
        Path publishedLog = dir.resolve("published.jsonl");
        Path report = dir.resolve(ctx.runId() + ".md");

        ObjectNode output = Json.object();
        output.put("file", ctx.baseDir().relativize(report).toString());

        for (JsonNode entry : JsonlFile.readAll(publishedLog)) {
            if (ctx.idempotencyKey().equals(entry.path("key").asText())) {
                return ToolResult.ok(output).asReused();
            }
        }

        String content = "# " + title + "\n\n" + markdown.strip() + "\n";
        AtomicFiles.write(report, content.getBytes(StandardCharsets.UTF_8));

        ObjectNode entry = Json.object();
        entry.put("key", ctx.idempotencyKey());
        entry.put("runId", ctx.runId());
        entry.put("file", output.get("file").asText());
        entry.put("title", title);
        JsonlFile.append(publishedLog, entry);
        return ToolResult.ok(output);
    }
}
