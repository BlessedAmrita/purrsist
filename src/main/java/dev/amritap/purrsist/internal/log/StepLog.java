// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.log;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.CRC32;

/**
 * The write-ahead log (WAL): an append-only file, one record per line.
 *
 * Line format:  {@code <crc32 as 8 hex chars> <compact json>\n}
 *
 * Three promises this class keeps:
 *  1. append() returns only after the bytes are on the physical disk (force/fsync).
 *     A plain write() only reaches the OS's memory cache and is lost on power failure.
 *  2. A half-written LAST line (torn write from a crash) is detected by its missing
 *     newline or wrong checksum, and cut off. Everything before it is kept.
 *  3. Damage anywhere ELSE is never silently skipped: it throws CorruptLogException.
 *
 * Only one process may write a given log (see RunLock). Readers that do not own
 * the run, such as the dashboard, use {@link #readOnly(Path)}, which never modifies the file.
 */
public final class StepLog implements AutoCloseable {

    private final Path path;
    private final FileChannel channel;
    private final List<LogRecord> records;
    private long nextSeq;

    private StepLog(Path path, FileChannel channel, List<LogRecord> records) {
        this.path = path;
        this.channel = channel;
        this.records = records;
        this.nextSeq = records.isEmpty() ? 1 : records.get(records.size() - 1).seq() + 1;
    }

    /** Opens (or creates) a log for writing. Recovers it first, truncating a torn tail. */
    public static StepLog openForWrite(Path path) {
        try {
            Files.createDirectories(path.toAbsolutePath().getParent());
            FileChannel channel = FileChannel.open(path,
                    StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            byte[] bytes = readAll(channel);
            Scan scan = scan(bytes);
            if (scan.validLength < bytes.length) {
                // Cut off the torn tail, and make the cut itself durable.
                channel.truncate(scan.validLength);
                channel.force(true);
            }
            channel.position(scan.validLength);
            return new StepLog(path, channel, new ArrayList<>(scan.records));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not open log " + path, e);
        }
    }

    /**
     * Reads a log without changing it. A torn tail is ignored, not truncated,
     * because only the run's own worker is allowed to modify the file.
     */
    public static List<LogRecord> readOnly(Path path) {
        if (!Files.exists(path)) {
            return List.of();
        }
        try {
            return scan(Files.readAllBytes(path)).records;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read log " + path, e);
        }
    }

    /** Appends one record and returns only once it is durable on disk. */
    public synchronized LogRecord append(RecordType type, ObjectNode data) {
        LogRecord record = new LogRecord(LogRecord.CURRENT_VERSION, nextSeq, type,
                System.currentTimeMillis(), data);
        byte[] line = encode(record);
        try {
            ByteBuffer buffer = ByteBuffer.wrap(line);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            // force(true) also syncs file metadata such as its length. We need that,
            // because appending makes the file longer.
            channel.force(true);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not append to log " + path, e);
        }
        records.add(record);
        nextSeq++;
        return record;
    }

    /** Every record in this log, oldest first. */
    public synchronized List<LogRecord> records() {
        return Collections.unmodifiableList(new ArrayList<>(records));
    }

    public Path path() {
        return path;
    }

    @Override
    public void close() {
        try {
            channel.close();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not close log " + path, e);
        }
    }

    // ---------------------------------------------------------------- encoding

    static byte[] encode(LogRecord record) {
        byte[] json = Json.compact(record.toJson()).getBytes(StandardCharsets.UTF_8);
        String prefix = String.format("%08x ", crc(json));
        byte[] prefixBytes = prefix.getBytes(StandardCharsets.US_ASCII);
        byte[] line = new byte[prefixBytes.length + json.length + 1];
        System.arraycopy(prefixBytes, 0, line, 0, prefixBytes.length);
        System.arraycopy(json, 0, line, prefixBytes.length, json.length);
        line[line.length - 1] = '\n';
        return line;
    }

    private static long crc(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        return crc.getValue();
    }

    // ---------------------------------------------------------------- recovery

    private record Scan(List<LogRecord> records, long validLength) {
    }

    /**
     * Walks the bytes line by line.
     *
     * The rule: a bad line is acceptable only if no good line comes after it. Then
     * it is the torn tail of a crash and validLength stops just before it. A bad
     * line followed by a good one is real corruption and throws.
     */
    static Scan scan(byte[] bytes) {
        List<LogRecord> records = new ArrayList<>();
        long expectedSeq = 1;
        int pos = 0;
        int validLength = 0;
        int firstBadOffset = -1;

        while (pos < bytes.length) {
            int newline = indexOf(bytes, (byte) '\n', pos);
            if (newline < 0) {
                break; // no newline: the final line was cut off mid-write
            }
            LogRecord record = decode(bytes, pos, newline);
            if (record == null) {
                if (firstBadOffset < 0) {
                    firstBadOffset = pos;
                }
            } else {
                if (firstBadOffset >= 0) {
                    throw new CorruptLogException("Damaged record followed by valid records", firstBadOffset);
                }
                if (record.seq() != expectedSeq) {
                    throw new CorruptLogException(
                            "Sequence gap: expected " + expectedSeq + " but found " + record.seq(), pos);
                }
                records.add(record);
                expectedSeq++;
                validLength = newline + 1;
            }
            pos = newline + 1;
        }
        return new Scan(List.copyOf(records), validLength);
    }

    /** Returns null for any line that is not a well-formed, checksum-valid record. */
    private static LogRecord decode(byte[] bytes, int start, int end) {
        int length = end - start;
        if (length < 10 || bytes[start + 8] != ' ') {
            return null;
        }
        long expectedCrc;
        try {
            expectedCrc = Long.parseLong(new String(bytes, start, 8, StandardCharsets.US_ASCII), 16);
        } catch (NumberFormatException e) {
            return null;
        }
        byte[] json = new byte[length - 9];
        System.arraycopy(bytes, start + 9, json, 0, json.length);
        if (crc(json) != expectedCrc) {
            return null;
        }
        try {
            JsonNode node = Json.parse(json);
            return LogRecord.fromJson(node);
        } catch (IllegalArgumentException e) {
            // Checksum matched but the content is not a record we understand:
            // treat it like any other bad line so the scan rules above decide.
            return null;
        }
    }

    private static int indexOf(byte[] bytes, byte target, int from) {
        for (int i = from; i < bytes.length; i++) {
            if (bytes[i] == target) {
                return i;
            }
        }
        return -1;
    }

    private static byte[] readAll(FileChannel channel) throws IOException {
        long size = channel.size();
        if (size > Integer.MAX_VALUE) {
            throw new IOException("Log larger than 2 GB is not supported");
        }
        ByteBuffer buffer = ByteBuffer.allocate((int) size);
        channel.position(0);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0) {
                break;
            }
        }
        return buffer.array();
    }
}
