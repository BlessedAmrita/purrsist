// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal;

/** Small text helpers shared by the CLI, the trace and the terminal view. */
public final class Text {

    private Text() {
    }

    /** One line, at most {@code max} characters, ending in "..." when cut. */
    public static String shorten(String text, int max) {
        String oneLine = text.replaceAll("\\s+", " ").strip();
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, Math.max(0, max - 3)) + "...";
    }
}
