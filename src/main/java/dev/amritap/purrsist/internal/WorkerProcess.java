// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Starts Purrsist itself as a separate worker process (same Java, same classpath).
 *
 * Used by the dashboard's Resume button, `purrsist demo` and the crash benchmark.
 * A separate process matters: the worker must be killable on its own, and the
 * dashboard must survive the worker crashing.
 */
public final class WorkerProcess {

    private WorkerProcess() {
    }

    public static List<String> javaCommand() {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return List.of(java, "-cp", System.getProperty("java.class.path"), "dev.amritap.purrsist.cli.Main");
    }

    /**
     * @param args   Purrsist arguments, e.g. ["resume", "run-123", "--runs-dir", "runs"]
     * @param log    where the worker's output is appended
     * @param extraEnv environment variables to add (may be empty)
     */
    public static Process start(List<String> args, Path log, Map<String, String> extraEnv) {
        List<String> command = new ArrayList<>(javaCommand());
        command.addAll(args);
        try {
            Files.createDirectories(log.toAbsolutePath().getParent());
            ProcessBuilder builder = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
            builder.environment().putAll(extraEnv);
            return builder.start();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not start a worker process", e);
        }
    }
}
