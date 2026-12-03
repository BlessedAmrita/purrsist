// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.log;

import com.fasterxml.jackson.databind.JsonNode;
import dev.amritap.purrsist.internal.Json;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Small append-only "one JSON object per line" files: approvals, the publish
 * purrsist, the execution counter.
 *
 * Simpler than StepLog (no checksums or sequence numbers) but it keeps the two
 * rules that matter:
 *  - every append is fsynced before returning;
 *  - a torn last line from a crash is repaired before the next append, so a
 *    new line never gets glued onto half of an old one.
 *
 * Appends take an exclusive OS file lock, because approvals.jsonl can be written
 * by both the dashboard and the CLI. Only one of them writes at any moment.
 */
public final class JsonlFile {

    private JsonlFile() {
    }

    public static void append(Path path, JsonNode value) {
        byte[] line = (Json.compact(value) + "\n").getBytes(StandardCharsets.UTF_8);
        try {
            Files.createDirectories(path.toAbsolutePath().getParent());
            try (FileChannel channel = FileChannel.open(path,
                    StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                long end = repairTornTail(channel);
                channel.position(end);
                ByteBuffer buffer = ByteBuffer.wrap(line);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not append to " + path, e);
        }
    }

    /** All complete lines. A final line without a newline is a torn write and is ignored. */
    public static List<JsonNode> readAll(Path path) {
        if (!Files.exists(path)) {
            return List.of();
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(path);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + path, e);
        }
        List<JsonNode> values = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == '\n') {
                String line = new String(bytes, start, i - start, StandardCharsets.UTF_8).trim();
                if (!line.isEmpty()) {
                    try {
                        values.add(Json.parse(line));
                    } catch (IllegalArgumentException e) {
                        throw new CorruptLogException("Unreadable line in " + path.getFileName(), start);
                    }
                }
                start = i + 1;
            }
        }
        return values;
    }

    /** If the file does not end in a newline, cut it back to the last complete line. */
    private static long repairTornTail(FileChannel channel) throws IOException {
        long size = channel.size();
        if (size == 0) {
            return 0;
        }
        ByteBuffer one = ByteBuffer.allocate(1);
        channel.read(one, size - 1);
        if (one.get(0) == '\n') {
            return size;
        }
        long pos = size - 1;
        while (pos > 0) {
            one.clear();
            channel.read(one, pos - 1);
            if (one.get(0) == '\n') {
                break;
            }
            pos--;
        }
        channel.truncate(pos);
        channel.force(true);
        return pos;
    }
}
