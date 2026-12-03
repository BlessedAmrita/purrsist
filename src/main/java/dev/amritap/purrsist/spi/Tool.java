// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.spi;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Something the agent can do.
 *
 * SPI = Service Provider Interface: the runtime only knows this interface, and
 * each tool is a swappable implementation.
 *
 * Contract every tool must keep, because the runtime may call execute() again
 * with the same idempotency key after a crash:
 *  - Check first whether this key's work is already done. If so, return the
 *    stored result marked reused, without doing the work again.
 *  - Make any lasting side effect (a file, a published report) happen at most
 *    once per key.
 *
 * Note what is NOT here: "does this tool need approval?". That is decided by the
 * job file, so users can change it without editing Java.
 */
public interface Tool {

    String name();

    String description();

    /** JSON Schema of the arguments. Sent to the LLM so it knows how to call the tool. */
    JsonNode argsSchema();

    ToolResult execute(ToolContext context, JsonNode args) throws InterruptedException;

    /**
     * Can execute() be called again with the same key, after a crash, without doing
     * the work twice? True for tools that keep the contract above. Tools that cannot
     * (an MCP server with no idempotency key) return false: the runtime then logs
     * TOOL_STARTED before calling them, and if a crash leaves it unclear whether the
     * call ran, it asks a person instead of repeating it.
     */
    default boolean safeToRepeat() {
        return true;
    }
}
