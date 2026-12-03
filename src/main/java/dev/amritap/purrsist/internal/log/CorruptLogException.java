// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.log;

/**
 * The log is damaged somewhere other than its last line.
 *
 * A crash can only ever damage the END of an append-only file (the record being
 * written when power went out). Damage in the middle means something else went
 * wrong: a disk error, a manual edit, a bug. Guessing past it could replay the
 * wrong history, so we refuse to start and say exactly where the damage is.
 */
public class CorruptLogException extends RuntimeException {

    private final long byteOffset;

    public CorruptLogException(String message, long byteOffset) {
        super(message + " (at byte " + byteOffset + ")");
        this.byteOffset = byteOffset;
    }

    public long byteOffset() {
        return byteOffset;
    }
}
