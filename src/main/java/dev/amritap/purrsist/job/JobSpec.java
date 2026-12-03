// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.job;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A validated job file.
 *
 * Every number or name a user might want to change lives here, not in Java:
 * budgets, which tools exist, which need approval, which model to use.
 *
 * @param snapshot the normalised job as JSON. It is written into RUN_STARTED, so a
 *                 resumed run uses the exact config it started with even if
 *                 someone edits the YAML file in between.
 * @param baseDir  folder of the original job file. Script paths resolve from here.
 */
public record JobSpec(String name, String goal, Map<String, JsonNode> tools, Set<String> approval,
                      Budgets budgets, JsonNode llm, ObjectNode snapshot, Path baseDir) {

    public record Budgets(int maxSteps, long maxTokens, int toolTimeoutSeconds,
                          int maxRetriesPerTool, List<Long> retryBackoffMillis,
                          long approvalPollMillis) {

        /** Backoff before retry number {@code attempt} (1-based). Repeats the last value if the list is short. */
        public long backoffFor(int attempt) {
            if (retryBackoffMillis.isEmpty()) {
                return 0;
            }
            int index = Math.min(attempt - 1, retryBackoffMillis.size() - 1);
            return retryBackoffMillis.get(Math.max(index, 0));
        }
    }

    public boolean needsApproval(String toolName) {
        return approval.contains(toolName);
    }
}
