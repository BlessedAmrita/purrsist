// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.tools.mcp;

/**
 * Something went wrong talking to an MCP server.
 *
 * The kind matters more than the message, because it answers the question the
 * runtime cares about: could the call have run on the server anyway?
 */
public final class McpException extends Exception {

    public enum Kind {
        /** The request was never sent (server would not start, handshake failed). Certainly did not run. */
        NOT_SENT(false),
        /** The server answered with a JSON-RPC error (unknown tool, bad arguments). Did not run. */
        REJECTED(false),
        /** Sent, but no answer in time. It may have run. */
        TIMED_OUT(true),
        /** Sent, then the server died or closed its output. It may have run. */
        CONNECTION_LOST(true),
        /** A person cancelled the run while we waited. It may have run. */
        CANCELLED(true);

        private final boolean mayHaveRun;

        Kind(boolean mayHaveRun) {
            this.mayHaveRun = mayHaveRun;
        }

        public boolean mayHaveRun() {
            return mayHaveRun;
        }
    }

    private final Kind kind;

    public McpException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public McpException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
