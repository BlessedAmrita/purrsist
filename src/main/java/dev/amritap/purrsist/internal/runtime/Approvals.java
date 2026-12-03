// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.log.JsonlFile;

import java.nio.file.Path;
import java.util.Optional;

/**
 * Human approve/deny decisions, stored in approvals.jsonl.
 *
 * Why a separate file instead of writing into the WAL: the WAL has exactly one
 * writer, the worker. If the dashboard also appended to it, two processes could
 * interleave bytes and corrupt it. So the dashboard writes here, and the worker
 * copies each decision into its own WAL as APPROVAL_GRANTED / APPROVAL_DENIED.
 * The first decision recorded for a key wins.
 */
public final class Approvals {

    private Approvals() {
    }

    /** Empty if nobody has decided yet; true for approve, false for deny. */
    public static Optional<Boolean> find(Path approvalsFile, String key) {
        for (JsonNode line : JsonlFile.readAll(approvalsFile)) {
            if (key.equals(line.path("key").asText())) {
                return Optional.of("approve".equals(line.path("decision").asText()));
            }
        }
        return Optional.empty();
    }

    public static void record(Path approvalsFile, String key, boolean approve, String by) {
        ObjectNode line = Json.object();
        line.put("key", key);
        line.put("decision", approve ? "approve" : "deny");
        line.put("by", by);
        line.put("at", System.currentTimeMillis());
        JsonlFile.append(approvalsFile, line);
    }
}
