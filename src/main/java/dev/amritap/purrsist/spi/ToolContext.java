// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.spi;

import java.nio.file.Path;
import java.time.Duration;
import java.util.function.BooleanSupplier;

/**
 * Everything a tool needs to know about the call it is running.
 *
 * @param runId          the run this call belongs to
 * @param idempotencyKey unique per tool call ("runId:step:index"). The SAME key is
 *                       passed again if the call is retried after a crash, so the
 *                       tool can check "did I already do this?" before acting.
 * @param runDir         this run's private folder (results, logs)
 * @param baseDir        folder of the job file. Relative paths in the job resolve from here.
 * @param timeout        how long one attempt may take
 * @param cancelRequested true once a person has asked the run to stop. Long-running
 *                        tools should check it now and then and stop early.
 */
public record ToolContext(String runId, String idempotencyKey, Path runDir, Path baseDir,
                          Duration timeout, BooleanSupplier cancelRequested) {

    /** The key made safe for use as a file name. */
    public String fileSafeKey() {
        return idempotencyKey.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
