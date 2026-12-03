// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.log;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/**
 * Measures what durability costs: appends per second with fsync after every
 * record (what StepLog does) versus without (fast, but lost on power failure).
 *
 * The gap between the two numbers is the price of the safety guarantee, and the
 * reason real databases batch several records into one fsync ("group commit").
 */
public final class LogBenchmark {

    private LogBenchmark() {
    }

    public static String run(int records) {
        try {
            Path dir = Files.createTempDirectory("purrsist-logbench");
            double synced = measure(dir.resolve("synced.wal"), records, true);
            double unsynced = measure(dir.resolve("unsynced.wal"), records, false);
            Files.deleteIfExists(dir.resolve("synced.wal"));
            Files.deleteIfExists(dir.resolve("unsynced.wal"));
            Files.deleteIfExists(dir);
            return String.format(Locale.ROOT, """
                    ## Log append benchmark (%d records of ~150 bytes)

                    | Mode | Appends per second | Time per append |
                    |---|---:|---:|
                    | fsync after every record (Purrsist) | %,.0f | %.3f ms |
                    | no fsync (unsafe) | %,.0f | %.3f ms |

                    Durability costs about %.0fx here. A single agent step (an LLM call or a
                    training run) takes seconds, so ~%.2f ms per record is not the bottleneck.
                    """, records, synced, 1000 / synced, unsynced, 1000 / unsynced,
                    unsynced / synced, 1000 / synced);
        } catch (IOException e) {
            throw new UncheckedIOException("Log benchmark failed", e);
        }
    }

    private static double measure(Path file, int records, boolean sync) throws IOException {
        ObjectNode data = Json.object();
        data.put("key", "run-20261202-101500-ab12:0:3");
        data.put("tool", "run_script");
        data.put("status", "OK");
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            long start = System.nanoTime();
            for (int i = 1; i <= records; i++) {
                byte[] line = StepLog.encode(new LogRecord(1, i, RecordType.TOOL_RESULT, 0, data));
                ByteBuffer buffer = ByteBuffer.wrap(line);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                if (sync) {
                    channel.force(true);
                }
            }
            double seconds = (System.nanoTime() - start) / 1e9;
            return records / seconds;
        }
    }
}
