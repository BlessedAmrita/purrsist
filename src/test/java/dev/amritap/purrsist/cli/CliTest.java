// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.cli;

import dev.amritap.purrsist.job.JobLoader;
import dev.amritap.purrsist.job.JobSpec;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class CliTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void initMakesAJobThatLoadsAndNeverOverwrites() throws Exception {
        Path dir = tmp.getRoot().toPath().resolve("My Sweep!");
        assertEquals(Main.OK, Init.run(dir));
        JobSpec job = JobLoader.load(dir.resolve("job.yaml"));
        assertEquals("my-sweep", job.name());
        assertTrue(Files.readString(dir.resolve("train.py")).contains("def train("));

        Files.writeString(dir.resolve("train.py"), "my own code");
        assertEquals(Main.USAGE, Init.run(dir));
        assertEquals("my own code", Files.readString(dir.resolve("train.py")));
    }

    @Test
    public void serveMovesToTheNextPortOnlyWhenNoneWasChosen() throws Exception {
        Path runs = tmp.newFolder("runs").toPath();
        try (ServerSocket busy = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            int taken = busy.getLocalPort();
            assertThrows(BindException.class, () -> Main.openDashboard(runs, "127.0.0.1", taken, 1, null));
            var server = Main.openDashboard(runs, "127.0.0.1", taken, 5, null);
            try {
                assertNotEquals(taken, server.port());
            } finally {
                server.stop();
            }
        }
    }

    @Test
    public void jobNamesAreSafe() {
        assertEquals("my-sweep", Init.jobName(Path.of("My Sweep!")));
        assertEquals("my-job", Init.jobName(Path.of("!!!")));
    }

    @Test
    public void recognisesWsl() {
        assertTrue(Main.isWsl("Linux version 6.18.33.2-microsoft-standard-WSL2 (root@...)"));
        assertFalse(Main.isWsl("Linux version 6.8.0-45-generic (buildd@lcy02-amd64-075)"));
    }
}
