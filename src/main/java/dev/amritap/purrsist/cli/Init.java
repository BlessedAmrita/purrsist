// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.cli;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * "purrsist init my-sweep": makes a folder with a job file and a script template, so
 * someone can go from nothing to a running, crash-safe job with their own code.
 * Never overwrites a file that already exists.
 */
final class Init {

    private static final List<String> FILES = List.of("job.yaml", "train.py");

    private Init() {
    }

    static int run(Path dir) {
        for (String name : FILES) {
            if (Files.exists(dir.resolve(name))) {
                System.err.println(dir.resolve(name) + " already exists. Pick a new folder name; init never "
                        + "overwrites your files.");
                return Main.USAGE;
            }
        }
        String jobName = jobName(dir);
        try {
            Files.createDirectories(dir);
            for (String name : FILES) {
                String text = template(name)
                        .replace("__NAME__", jobName)
                        .replace("__DIR__", dir.toString());
                Files.writeString(dir.resolve(name), text, StandardCharsets.UTF_8);
            }
            dir.resolve("train.py").toFile().setExecutable(true);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not create " + dir, e);
        }
        System.out.println("Made " + dir + "/ with:");
        System.out.println("  job.yaml   what the agent may do: scripts, approvals, budgets, which LLM");
        System.out.println("  train.py   your code goes in train(); it already follows the contract");
        System.out.println();
        System.out.println("Try it now (no API key needed):");
        String job = dir.resolve("job.yaml").toString();
        System.out.println("  purrsist run " + (job.contains(" ") ? "\"" + job + "\"" : job));
        System.out.println("Then put your real work in train() and change the grid in job.yaml.");
        return Main.OK;
    }

    /** "my sweep!" -> "my-sweep": job names show up in file names and the dashboard. */
    static String jobName(Path dir) {
        Path last = dir.toAbsolutePath().normalize().getFileName();
        String raw = last == null ? "my-job" : last.toString().toLowerCase(Locale.ROOT);
        String clean = raw.replaceAll("[^a-z0-9]+", "-").replaceAll("(^-+|-+$)", "");
        return clean.isEmpty() ? "my-job" : clean;
    }

    private static String template(String name) throws IOException {
        try (InputStream in = Init.class.getResourceAsStream("/init/" + name)) {
            if (in == null) {
                throw new IOException("Template " + name + " is missing from the jar");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
