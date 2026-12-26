// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.nio.file.Files;
import java.nio.file.Path;

public final class PackageRebootTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("package-reboot");
        Path marker = dir.resolve(PackageReboot.NAME);
        try {
            BackupAccess access = new BackupAccess();
            for (BackupAccess.Action action : new BackupAccess.Action[]{
                    BackupAccess.Action.VERIFY, BackupAccess.Action.DISCARD}) {
                check(access.beginBackup(action));
                Files.createFile(marker);
                PackageReboot old = new PackageReboot(dir.toFile(), 1);
                PackageReboot retired = new PackageReboot(dir.toFile(), 2);
                PackageReboot replacement = new PackageReboot(dir.toFile(), 2);
                check(old.pending() && retired.pending() && replacement.pending());
                // Android recreated the panel during maintenance. Its workers
                // may wake in either order with exactly the same boot number.
                retired.retire();
                access.endBackup();
                try (BackupAccess.Writer writer = access.awaitReboot()) {
                    check(writer != null && !old.claim(2) && Files.exists(marker));
                    check(!retired.claim(2) && replacement.pending());
                    check(replacement.claim(2) && !Files.exists(marker));
                    check(!replacement.claim(2) && !retired.claim(2) && !old.claim(2));
                }
                // A fresh boot forgets the previous request. A delayed worker
                // cannot delete the replacement guest's new marker.
                Files.createFile(marker);
                check(!replacement.claim(3) && Files.exists(marker));
                Files.delete(marker);
                check(!new PackageReboot(dir.toFile(), 3).pending());
            }
        } finally {
            Files.deleteIfExists(marker);
            Files.delete(dir);
        }
        System.out.println("PackageRebootTest passed");
    }
}
