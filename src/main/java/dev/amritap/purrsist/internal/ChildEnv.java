// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal;

import dev.amritap.purrsist.job.JobSpec;

import java.util.Set;

/**
 * Environment rules for processes Purrsist starts for tools (your scripts, MCP servers).
 *
 * They inherit your environment, so they can use their own settings and keys, but not
 * Purrsist's LLM key: a tool has no reason to hold it, and a script that logs its
 * environment would leak it. Least privilege: only the worker sees that key.
 * Which variable that is depends on the job (llm.apiKeyEnv), so it is worked out per job.
 */
public final class ChildEnv {

    private ChildEnv() {
    }

    /** The variables tools of this job must not see. */
    public static Set<String> secretsOf(JobSpec job) {
        return job.llmApiKeyEnv().map(Set::of).orElse(Set.of());
    }

    public static ProcessBuilder forTool(ProcessBuilder builder, Set<String> secrets) {
        builder.environment().keySet().removeAll(secrets);
        return builder;
    }
}
