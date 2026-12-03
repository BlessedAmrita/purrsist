// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.log;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;

/**
 * One line of the write-ahead log.
 *
 * @param v    format version, so old logs stay readable if the shape changes later
 * @param seq  1, 2, 3 ... with no gaps. Order comes from seq, never from the clock,
 *             because clocks can jump backwards (NTP sync, daylight saving, VM pause).
 * @param type what happened
 * @param at   wall-clock millis, for humans reading the trace only
 * @param data the event's details
 */
public record LogRecord(int v, long seq, RecordType type, long at, ObjectNode data) {

    public static final int CURRENT_VERSION = 1;

    public ObjectNode toJson() {
        ObjectNode node = Json.object();
        node.put("v", v);
        node.put("seq", seq);
        node.put("type", type.name());
        node.put("at", at);
        node.set("data", data);
        return node;
    }

    public static LogRecord fromJson(JsonNode node) {
        int version = node.path("v").asInt(-1);
        if (version != CURRENT_VERSION) {
            throw new IllegalArgumentException("Unsupported record version " + version);
        }
        JsonNode data = node.get("data");
        if (data == null || !data.isObject()) {
            throw new IllegalArgumentException("Record has no data object");
        }
        return new LogRecord(
                version,
                node.path("seq").asLong(-1),
                RecordType.valueOf(node.path("type").asText()),
                node.path("at").asLong(0),
                (ObjectNode) data);
    }
}
