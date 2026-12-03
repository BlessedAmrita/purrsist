// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.log.JsonlFile;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Stops scripts left running by a worker that was killed.
 *
 * kill -9 on the Java worker does not kill the Python script it started. That
 * orphan keeps using CPU (and a GPU, for real training) while the resumed worker
 * starts the same run again. Its output can never be published (each attempt has
 * its own temp file), but it should not keep running either.
 *
 * So every script's PID is recorded in children.jsonl when it starts. When a
 * worker takes over a run (it holds the run lock, so no other live worker owns
 * those scripts), it stops any recorded script that is still alive.
 *
 * PIDs get reused by the OS, so a PID alone could point at an unrelated process.
 * We also record the process start time and only stop a process whose PID AND
 * start time both match.
 */
public final class OrphanReaper {

    private OrphanReaper() {
    }

    /** Records a script the worker just started. */
    public static void record(Path childrenFile, String key, ProcessHandle process) {
        ObjectNode line = Json.object();
        line.put("key", key);
        line.put("pid", process.pid());
        process.info().startInstant().ifPresent(start -> line.put("started", start.toEpochMilli()));
        JsonlFile.append(childrenFile, line);
    }

    /** Stops every recorded script that is still running. Returns how many were stopped. */
    public static int reap(Path childrenFile) {
        int stopped = 0;
        for (JsonNode line : JsonlFile.readAll(childrenFile)) {
            Optional<ProcessHandle> process = ProcessHandle.of(line.path("pid").asLong(-1));
            if (process.isEmpty() || !process.get().isAlive() || !sameStart(process.get(), line)) {
                continue;
            }
            stopTree(process.get());
            stopped++;
        }
        return stopped;
    }

    /** Kills a process and everything it started, and waits briefly for them to exit. */
    public static void stopTree(ProcessHandle process) {
        List<ProcessHandle> descendants = process.descendants().toList();
        process.destroyForcibly();
        descendants.forEach(ProcessHandle::destroyForcibly);
        try {
            process.onExit().get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            // Waiting is best effort; destroyForcibly has already been sent.
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static boolean sameStart(ProcessHandle process, JsonNode line) {
        if (!line.has("started")) {
            return false; // cannot prove it is ours, so leave it alone
        }
        Optional<Instant> start = process.info().startInstant();
        // Some systems round start times; allow one second of difference.
        return start.isPresent() && Math.abs(start.get().toEpochMilli() - line.get("started").asLong()) < 1000;
    }
}
