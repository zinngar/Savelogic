package com.zinngar.savelogic.util;

import com.zinngar.savelogic.backup.BackupPruner;

import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/** Checks that there is room on the disk before writing something big, so it fails at once with a clear reason. */
public final class DiskSpace {

    /** Room left over on top of what is needed, for the game's own files and anything else writing meanwhile. */
    static final long MARGIN = 100L << 20;

    private DiskSpace() {
    }

    /**
     * Throws a RuntimeException that tells the player how much space is needed and how much is free, if the disk
     * that dir is on has less than need bytes (plus a margin) free. Does nothing if the free space can't be read.
     */
    public static void require(Path dir, long need, String forWhat) {
        long free = usableSpace(dir);
        if (free >= 0 && free < need + MARGIN) {
            throw new RuntimeException("Not enough disk space " + forWhat + ": it needs about "
                    + BackupPruner.describe(need + MARGIN) + " and " + BackupPruner.describe(free)
                    + " is free. Free up some space and try again.");
        }
    }

    /** Whether the two folders are on the same disk; true if that can't be told, which is the safer guess. */
    public static boolean sameDisk(Path a, Path b) {
        FileStore storeA = store(a);
        FileStore storeB = store(b);
        return storeA == null || storeB == null || Objects.equals(storeA, storeB);
    }

    /** Free bytes on the disk that dir is (or would be) on, or -1 if that can't be read. */
    public static long usableSpace(Path dir) {
        FileStore store = store(dir);
        try {
            return store == null ? -1 : store.getUsableSpace();
        } catch (Exception e) {
            return -1;
        }
    }

    /** The disk of dir, or of its nearest folder that exists. */
    private static FileStore store(Path dir) {
        Path existing = dir.toAbsolutePath();
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        try {
            return existing == null ? null : Files.getFileStore(existing);
        } catch (Exception e) {
            return null;
        }
    }
}
