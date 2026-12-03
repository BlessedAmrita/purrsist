// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.runtime;

import java.util.HashMap;
import java.util.Map;

/**
 * Deliberate crashes at exact moments, for testing.
 *
 * Random kill -9 finds bugs by luck. This hits the dangerous moments on purpose.
 * Set PURRSIST_CRASH_AT=EVENT:N to die at the Nth time EVENT happens in this process.
 * EVENT is a record type (e.g. TOOL_INTENT: die right after logging it) or
 * TOOL_EXEC (die after a tool ran but BEFORE its result was logged, the most
 * dangerous window of all).
 *
 * It uses Runtime.halt(), not System.exit(). exit() runs shutdown hooks and
 * finally-blocks, which could tidy up and hide bugs. A real power cut doesn't
 * tidy up. halt() stops the JVM on the spot, like kill -9.
 */
public final class CrashPoints implements AgentRuntime.CrashHook {

    private final String event;
    private final int occurrence;
    private final Map<String, Integer> seen = new HashMap<>();

    private CrashPoints(String event, int occurrence) {
        this.event = event;
        this.occurrence = occurrence;
    }

    /** Reads PURRSIST_CRASH_AT. Returns a hook that does nothing if it is not set. */
    public static AgentRuntime.CrashHook fromEnvironment() {
        String spec = System.getenv("PURRSIST_CRASH_AT");
        if (spec == null || spec.isBlank()) {
            return e -> { };
        }
        String[] parts = spec.split(":");
        if (parts.length != 2) {
            throw new IllegalArgumentException("PURRSIST_CRASH_AT must look like TOOL_EXEC:2, got " + spec);
        }
        return new CrashPoints(parts[0].strip(), Integer.parseInt(parts[1].strip()));
    }

    @Override
    public void at(String eventName) {
        int count = seen.merge(eventName, 1, Integer::sum);
        if (eventName.equals(event) && count == occurrence) {
            System.err.println("[purrsist] PURRSIST_CRASH_AT reached " + eventName + ":" + count + ", halting");
            Runtime.getRuntime().halt(137);
        }
    }
}
