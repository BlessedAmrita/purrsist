// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.runtime;

import dev.amritap.purrsist.internal.Json;
import dev.amritap.purrsist.internal.log.JsonlFile;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class OrphanReaperTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void stopsARecordedScriptThatOutlivedItsWorker() throws Exception {
        Path children = tmp.getRoot().toPath().resolve("children.jsonl");
        Process orphan = new ProcessBuilder("sleep", "60").start();
        OrphanReaper.record(children, "run:0:0", orphan.toHandle());

        assertEquals(1, OrphanReaper.reap(children));
        assertTrue(orphan.waitFor(5, TimeUnit.SECONDS));
        assertEquals(0, OrphanReaper.reap(children)); // nothing left to stop
    }

    @Test
    public void neverStopsAProcessWhosePidWasReused() throws Exception {
        Path children = tmp.getRoot().toPath().resolve("children.jsonl");
        Process unrelated = new ProcessBuilder("sleep", "60").start();
        try {
            // Same PID, but a start time that does not match: the PID now belongs to someone else.
            JsonlFile.append(children, Json.object().put("key", "run:0:0")
                    .put("pid", unrelated.pid()).put("started", 1_000L));
            assertEquals(0, OrphanReaper.reap(children));
            assertFalse(unrelated.waitFor(300, TimeUnit.MILLISECONDS));
        } finally {
            unrelated.destroyForcibly();
        }
    }
}
