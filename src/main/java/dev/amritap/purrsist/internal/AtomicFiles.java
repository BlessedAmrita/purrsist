// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * Writes a file so that readers see either the old version or the complete new
 * one, never half of it.
 *
 * Steps: write to "name.tmp" -> fsync it -> rename over "name" -> fsync the folder.
 * The rename is atomic (all-or-nothing) on Linux and macOS. The folder fsync makes
 * the rename itself survive a power cut, because a file's name lives in its folder.
 */
public final class AtomicFiles {

    private AtomicFiles() {
    }

    public static void write(Path target, byte[] content) {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        try {
            Files.createDirectories(target.toAbsolutePath().getParent());
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(content);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            publish(tmp, target);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write " + target, e);
        }
    }

    /** Renames an already-complete file into place. Used when a script wrote the tmp file. */
    public static void publish(Path completeFile, Path target) {
        try {
            try (FileChannel channel = FileChannel.open(completeFile, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            Files.move(completeFile, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            syncDirectory(target.toAbsolutePath().getParent());
        } catch (IOException e) {
            throw new UncheckedIOException("Could not move " + completeFile + " to " + target, e);
        }
    }

    private static void syncDirectory(Path dir) throws IOException {
        // Windows cannot open a folder as a channel; there the rename is durable
        // through the filesystem's own journal, so this step is skipped by design.
        if (System.getProperty("os.name", "").toLowerCase().startsWith("windows")) {
            return;
        }
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
