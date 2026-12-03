// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.log.JsonlFile;

import java.nio.file.Path;
import java.util.Optional;

/**
 * Requests from people to a running worker, stored in control.jsonl. Today the
 * only request is "cancel".
 *
 * Same pattern as Approvals, for the same reason: the dashboard and CLI must
 * never write the WAL (one writer per file). They write here, and the worker
 * checks this file between steps and records RUN_CANCELLED in its own log.
 */
public final class Control {

    private Control() {
    }

    public static void requestCancel(Path controlFile, String by, String reason) {
        ObjectNode line = Json.object();
        line.put("action", "cancel");
        line.put("by", by);
        line.put("reason", reason == null || reason.isBlank() ? "Cancelled by a person" : reason);
        line.put("at", System.currentTimeMillis());
        JsonlFile.append(controlFile, line);
    }

    /** The first cancel request, if any. */
    public static Optional<JsonNode> cancelRequest(Path controlFile) {
        for (JsonNode line : JsonlFile.readAll(controlFile)) {
            if ("cancel".equals(line.path("action").asText())) {
                return Optional.of(line);
            }
        }
        return Optional.empty();
    }
}
