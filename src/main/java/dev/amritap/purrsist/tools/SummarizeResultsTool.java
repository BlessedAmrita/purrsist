// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.spi.Tool;
import dev.amritap.purrsist.spi.ToolContext;
import dev.amritap.purrsist.spi.ToolResult;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Collects every finished result of this run into one ranked table.
 *
 * It only reads files and changes nothing, so it is naturally safe to repeat
 * after a crash and needs no idempotency handling. Output is sorted (best metric
 * first, then by key), so the same results always produce the same table.
 */
public final class SummarizeResultsTool implements Tool {

    @Override
    public String name() {
        return "summarize_results";
    }

    @Override
    public String description() {
        return "Ranks all finished script results of this run by a metric from their JSON output.";
    }

    @Override
    public JsonNode argsSchema() {
        ObjectNode schema = Json.object();
        schema.put("type", "object");
        ObjectNode metric = schema.putObject("properties").putObject("metric");
        metric.put("type", "string");
        metric.put("description", "Field in each script's output to rank by, e.g. val_acc");
        schema.putArray("required").add("metric");
        return schema;
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String metric = args.path("metric").asText("");
        if (metric.isBlank()) {
            return ToolResult.failed("Argument 'metric' is required", false);
        }
        Path resultsDir = ctx.runDir().resolve("results");
        List<JsonNode> envelopes = readEnvelopes(resultsDir);

        record Row(String key, JsonNode args, double value) {
        }
        List<Row> rows = new ArrayList<>();
        ArrayNode missing = Json.array();
        for (JsonNode envelope : envelopes) {
            JsonNode value = envelope.path("output").path(metric);
            if (value.isNumber()) {
                rows.add(new Row(envelope.path("key").asText(), envelope.path("args"), value.asDouble()));
            } else {
                missing.add(envelope.path("key").asText());
            }
        }
        rows.sort(Comparator.comparingDouble(Row::value).reversed().thenComparing(Row::key));

        ObjectNode output = Json.object();
        output.put("metric", metric);
        output.put("count", rows.size());
        ArrayNode table = output.putArray("rows");
        for (Row row : rows) {
            ObjectNode r = table.addObject();
            r.put("key", row.key());
            r.set("args", row.args());
            r.put("value", row.value());
        }
        output.set("missingMetric", missing);
        if (rows.isEmpty()) {
            return ToolResult.okEmpty(output, "No finished results contain metric '" + metric + "'");
        }
        output.set("best", table.get(0));
        return ToolResult.ok(output);
    }

    private static List<JsonNode> readEnvelopes(Path resultsDir) {
        if (!Files.isDirectory(resultsDir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(resultsDir)) {
            List<Path> sorted = files.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted().toList();
            List<JsonNode> envelopes = new ArrayList<>();
            for (Path file : sorted) {
                envelopes.add(Json.parse(Files.readAllBytes(file)));
            }
            return envelopes;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read results in " + resultsDir, e);
        }
    }
}
