// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.log;

/**
 * Every kind of event a run can write to its log.
 *
 * The log is the single source of truth: a run's state is never stored anywhere
 * else, it is always rebuilt by reading these records in order (see RunState.fold).
 */
public enum RecordType {
    /** First record. Holds a snapshot of the job file so config cannot change mid-run. */
    RUN_STARTED,
    /** Written each time a worker picks the run up again after it stopped. */
    RUN_RESUMED,
    /** "I am about to ask the LLM for step N." */
    LLM_REQUESTED,
    /** The LLM's full answer for step N. On replay we reuse this instead of asking again. */
    LLM_RESPONDED,
    /** "I am about to run tool X with these args." Written BEFORE the tool runs. */
    TOOL_INTENT,
    /**
     * "I am calling the tool NOW." Only for tools that are not safe to repeat (most MCP
     * tools). If the log ends here, the call may or may not have happened, so on resume
     * a person decides whether to run it again.
     */
    TOOL_STARTED,
    /**
     * The tool needs a human yes/no before it may run. With "repeat": true, the question
     * is instead "this call may already have run before a crash; run it again?".
     */
    APPROVAL_REQUESTED,
    APPROVAL_GRANTED,
    APPROVAL_DENIED,
    /** One failed attempt that will be retried. Kept for the audit trail. */
    TOOL_ATTEMPT_FAILED,
    /** The final outcome of a tool call. Written AFTER the tool ran. */
    TOOL_RESULT,
    RUN_COMPLETED,
    RUN_FAILED,
    /** A person asked the run to stop. Final, like COMPLETED and FAILED. */
    RUN_CANCELLED
}
