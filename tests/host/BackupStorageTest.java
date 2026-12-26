// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

public final class BackupStorageTest {
    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static boolean delete(File file) {
        if (Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            File[] files = file.listFiles();
            if (files == null) return false;
            for (File child : files) if (!delete(child)) return false;
        }
        return file.delete() || Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    private static void exchange(Path active, Path saved) throws Exception {
        BackupStorage.Exchange before = new BackupStorage.Exchange(active.toFile(), saved.toFile());
        check(before.outcome() == BackupStorage.Outcome.UNCHANGED, "worker stopped before exchange");
        Path moved = Files.move(active, active.resolveSibling("moved"));
        check(before.outcome() == BackupStorage.Outcome.UNKNOWN, "missing directory");
        Files.createSymbolicLink(active, moved);
        check(before.outcome() == BackupStorage.Outcome.UNKNOWN, "linked replacement");
        Files.delete(active);
        Files.move(saved, active);
        Files.createDirectory(saved);
        check(before.outcome() == BackupStorage.Outcome.UNKNOWN, "only one identity matches");
        Files.delete(saved);
        Files.move(moved, saved);
        check(before.outcome() == BackupStorage.Outcome.SWITCHED, "worker stopped after exchange");
        check(new BackupStorage.Exchange(active.toFile(), active.toFile()).outcome()
                == BackupStorage.Outcome.UNKNOWN, "indistinguishable inputs");
        Files.move(active, moved);
        Files.move(saved, active);
        Files.move(moved, saved);
    }

    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("backup-storage-");
        try {
            Path active = Files.createDirectories(home.resolve("root/private/var"));
            Path base = Files.createDirectory(home.resolve("iphone-backup"));
            Path saved = Files.createDirectories(base.resolve("saved/data"));
            Path marker = Files.createFile(active.resolve("keep"));
            Path rollback = Files.createFile(saved.resolve("keep"));
            exchange(active, saved);
            BackupStorage storage = new BackupStorage(base.toFile());
            check(!storage.unfinished(), "clean install");
            Files.createDirectories(base.resolve("incoming/stage/data"));
            Files.createSymbolicLink(base.resolve("incoming/stage/data/link"), active);
            check(storage.unfinished(), "interrupted staging visible");
            check(storage.cleanup(BackupStorageTest::delete), "remove just staging");
            check(storage.cleanup(BackupStorageTest::delete), "a stale retry is safe");
            check(Files.exists(marker) && Files.exists(rollback), "both copies intact");

            // Interrupt after saved has been renamed and one file has gone.
            Files.createFile(saved.resolve("partial"));
            check(!storage.discard(dir -> {
                if (!dir.exists()) return true;
                check(new File(dir, "data/partial").delete(), "partial deletion");
                return false;
            }), "incomplete deletion reported");
            BackupStorage reopened = new BackupStorage(base.toFile());
            check(!reopened.saved.exists() && reopened.unfinished(), "restart after rename");
            check(!reopened.cleanup(dir -> false) && reopened.unfinished(), "failure remains retryable");
            check(reopened.cleanup(BackupStorageTest::delete) && !reopened.unfinished(), "finish deleting");
            check(Files.exists(marker), "active data preserved");
            Path alias = Files.createSymbolicLink(home.resolve("alias"), base);
            check(!new BackupStorage(alias.toFile()).cleanup(dir -> {
                throw new AssertionError("followed a linked work directory");
            }), "reject linked work directory");
            System.out.println("BackupStorage OK");
        } finally {
            check(delete(home.toFile()), "remove fixture");
        }
    }
}
