// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal.log;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * "This run is being worked on by me." Stops two workers resuming the same run.
 *
 * Uses an OS file lock instead of, say, writing a "locked" file, because the OS
 * releases the lock automatically when the process dies, even after kill -9.
 * A lock file would be left behind after a crash and block the resume forever.
 *
 * Note: FileLock is per JVM process. It does not stop two threads in the
 * same process. That is fine here because each run has one worker thread.
 */
public final class RunLock implements AutoCloseable {

    private final FileChannel channel;
    private final FileLock lock;

    private RunLock(FileChannel channel, FileLock lock) {
        this.channel = channel;
        this.lock = lock;
    }

    /**
     * Takes the lock, retrying briefly. The dashboard probes the lock for a moment
     * to show whether a run is active, so a short retry avoids a false "busy".
     */
    public static RunLock acquire(Path lockFile, long waitMillis) {
        long deadline = System.currentTimeMillis() + waitMillis;
        try {
            Files.createDirectories(lockFile.toAbsolutePath().getParent());
            FileChannel channel = FileChannel.open(lockFile,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            while (true) {
                FileLock lock = tryLock(channel);
                if (lock != null) {
                    return new RunLock(channel, lock);
                }
                if (System.currentTimeMillis() >= deadline) {
                    channel.close();
                    throw new IllegalStateException(
                            "Run is already active in another process (lock held: " + lockFile + ")");
                }
                sleep(50);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not lock " + lockFile, e);
        }
    }

    /** True if some live process currently holds the lock. */
    public static boolean isHeld(Path lockFile) {
        if (!Files.exists(lockFile)) {
            return false;
        }
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE)) {
            FileLock lock = tryLock(channel);
            if (lock == null) {
                return true;
            }
            lock.release();
            return false;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not probe lock " + lockFile, e);
        }
    }

    private static FileLock tryLock(FileChannel channel) throws IOException {
        try {
            return channel.tryLock();
        } catch (OverlappingFileLockException e) {
            return null; // held by this same JVM
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for run lock", e);
        }
    }

    @Override
    public void close() {
        try {
            lock.release();
            channel.close();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not release run lock", e);
        }
    }
}
