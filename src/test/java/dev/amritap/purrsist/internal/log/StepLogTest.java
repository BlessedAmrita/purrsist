// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.log;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Each test is named after the failure it proves the log survives. */
public class StepLogTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static ObjectNode data(String key, int value) {
        ObjectNode node = Json.object();
        node.put(key, value);
        return node;
    }

    private Path writeThree() throws Exception {
        Path wal = tmp.getRoot().toPath().resolve("steps.wal");
        try (StepLog log = StepLog.openForWrite(wal)) {
            log.append(RecordType.RUN_STARTED, data("a", 1));
            log.append(RecordType.LLM_REQUESTED, data("b", 2));
            log.append(RecordType.LLM_RESPONDED, data("c", 3));
        }
        return wal;
    }

    @Test
    public void recordsSurviveCloseAndReopen() throws Exception {
        Path wal = writeThree();
        try (StepLog log = StepLog.openForWrite(wal)) {
            List<LogRecord> records = log.records();
            assertEquals(3, records.size());
            assertEquals(RecordType.LLM_RESPONDED, records.get(2).type());
            assertEquals(3, records.get(2).data().get("c").asInt());
            // Sequence numbers continue where they left off.
            assertEquals(4, log.append(RecordType.TOOL_INTENT, data("d", 4)).seq());
        }
    }

    @Test
    public void tornTailWithoutNewlineIsTruncated() throws Exception {
        Path wal = writeThree();
        long goodLength = Files.size(wal);
        // Simulate power loss mid-write: half a line, no newline.
        Files.write(wal, "1234abcd {\"v\":1,\"seq\":4,\"ty".getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.APPEND);

        try (StepLog log = StepLog.openForWrite(wal)) {
            assertEquals(3, log.records().size());
            assertEquals(4, log.append(RecordType.TOOL_INTENT, data("d", 4)).seq());
        }
        assertEquals(4, StepLog.readOnly(wal).size());
        assertTrue(Files.size(wal) > goodLength);
    }

    @Test
    public void tornTailWithBadChecksumIsTruncated() throws Exception {
        Path wal = writeThree();
        // A complete-looking last line whose checksum does not match: also a torn write.
        Files.write(wal, "00000000 {\"v\":1,\"seq\":4,\"type\":\"TOOL_INTENT\",\"at\":0,\"data\":{}}\n"
                .getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        try (StepLog log = StepLog.openForWrite(wal)) {
            assertEquals(3, log.records().size());
        }
    }

    @Test
    public void damageInTheMiddleIsRefusedNotSkipped() throws Exception {
        Path wal = writeThree();
        byte[] bytes = Files.readAllBytes(wal);
        int secondLineStart = indexOf(bytes, (byte) '\n') + 1;
        bytes[secondLineStart + 20] ^= 0x01; // flip one bit inside record 2
        Files.write(wal, bytes);

        try {
            StepLog.openForWrite(wal);
            fail("Expected CorruptLogException");
        } catch (CorruptLogException e) {
            assertEquals(secondLineStart, e.byteOffset());
        }
    }

    @Test
    public void sequenceGapIsRefused() throws Exception {
        Path wal = tmp.getRoot().toPath().resolve("steps.wal");
        LogRecord one = new LogRecord(1, 1, RecordType.RUN_STARTED, 0, data("a", 1));
        LogRecord three = new LogRecord(1, 3, RecordType.LLM_REQUESTED, 0, data("b", 2));
        Files.write(wal, concat(StepLog.encode(one), StepLog.encode(three)));
        try {
            StepLog.readOnly(wal);
            fail("Expected CorruptLogException");
        } catch (CorruptLogException e) {
            assertTrue(e.getMessage().contains("expected 2"));
        }
    }

    @Test
    public void readOnlyNeverModifiesTheFile() throws Exception {
        Path wal = writeThree();
        Files.write(wal, "half a line".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        byte[] before = Files.readAllBytes(wal);
        assertEquals(3, StepLog.readOnly(wal).size());
        assertArrayEquals(before, Files.readAllBytes(wal));
    }

    @Test
    public void tenThousandRecordsRoundTrip() throws Exception {
        Path wal = tmp.getRoot().toPath().resolve("big.wal");
        try (StepLog log = StepLog.openForWrite(wal)) {
            for (int i = 0; i < 10_000; i++) {
                log.append(RecordType.TOOL_RESULT, data("i", i));
            }
        }
        List<LogRecord> records = StepLog.readOnly(wal);
        assertEquals(10_000, records.size());
        assertEquals(9_999, records.get(9_999).data().get("i").asInt());
    }

    private static int indexOf(byte[] bytes, byte b) {
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == b) {
                return i;
            }
        }
        return -1;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
