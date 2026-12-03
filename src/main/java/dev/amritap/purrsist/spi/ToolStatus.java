// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.spi;

/**
 * How a tool call ended.
 *
 * OK_EMPTY and FAILED are deliberately different. "Ran fine, found nothing" and
 * "could not run" must never look the same to the agent or to a person reading
 * the report. It is the same rule as a clinician telling "no allergies recorded"
 * apart from "allergy service was down".
 */
public enum ToolStatus {
    OK,
    OK_EMPTY,
    FAILED,
    TIMED_OUT,
    DENIED
}
