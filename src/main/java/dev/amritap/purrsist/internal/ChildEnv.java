// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal;

import java.util.Set;

/**
 * Environment rules for processes Purrsist starts for tools (your scripts, MCP servers).
 *
 * They inherit your environment, so they can use their own settings and keys, but not
 * Purrsist's LLM key: a tool has no reason to hold it, and a script that logs its
 * environment would leak it. Least privilege: only the worker sees that key.
 */
public final class ChildEnv {

    /** Secrets only Purrsist itself uses. */
    public static final Set<String> PURRSIST_SECRETS = Set.of("GEMINI_API_KEY");

    private ChildEnv() {
    }

    public static ProcessBuilder forTool(ProcessBuilder builder) {
        builder.environment().keySet().removeAll(PURRSIST_SECRETS);
        return builder;
    }
}
