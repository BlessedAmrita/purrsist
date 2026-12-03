// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.log;

import com.fasterxml.jackson.databind.JsonNode;
import dev.amritap.purrsist.internal.Json;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class JsonlFileTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void appendAfterTornLineDoesNotGlueLinesTogether() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("approvals.jsonl");
        JsonlFile.append(file, Json.object().put("key", "a"));
        Files.write(file, "{\"key\":\"half".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);

        assertEquals(1, JsonlFile.readAll(file).size()); // torn line ignored on read
        JsonlFile.append(file, Json.object().put("key", "b"));

        List<JsonNode> lines = JsonlFile.readAll(file);
        assertEquals(2, lines.size());
        assertEquals("b", lines.get(1).get("key").asText());
    }

    @Test
    public void missingFileReadsAsEmpty() {
        assertEquals(0, JsonlFile.readAll(tmp.getRoot().toPath().resolve("nope.jsonl")).size());
    }
}
