// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class BackupVolumesTest {
    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static void unknown(File folder, long inode) throws IOException {
        try { BackupVolumes.suffix(folder, inode); }
        catch (IOException expected) { return; }
        throw new AssertionError("unexpected known volume: " + inode);
    }

    public static void main(String[] args) throws Exception {
        testReinstall();
        Path home = Files.createTempDirectory("document-volumes");
        File files = home.toFile();
        File record = home.resolve("iphone-backup").toFile();
        check(BackupVolumes.documentSuffix(files).isEmpty(), "no backup directory required");
        check(!record.exists(), "listing roots creates no state");
        Path a = Files.createDirectories(home.resolve("root/private/var"));
        Path b = Files.createDirectories(record.toPath().resolve("incoming/data"));
        Path map = record.toPath().resolve("document-volumes");
        long original = (long) Files.getAttribute(a, "unix:ino");
        long incoming = (long) Files.getAttribute(b, "unix:ino");
        try {
            check(BackupVolumes.suffix(record, original).isEmpty(), "existing document IDs before restore");
            BackupVolumes.prepare(files, b.getParent().toFile(), true);
            check(BackupVolumes.suffix(record, original).isEmpty(), "crash before exchange keeps original IDs");
            String restored = BackupVolumes.suffix(record, incoming);
            check(!restored.isEmpty(), "same path in different copies gets different document IDs");
            Files.move(a, home.resolve("saved"));
            Files.move(b, a);
            check(restored.equals(BackupVolumes.documentSuffix(files)), "grant follows active directory");
            Files.move(a, b);
            Files.move(home.resolve("saved"), a);
            BackupVolumes.prepare(record, incoming, original, false);
            check(BackupVolumes.suffix(record, original).isEmpty(), "rollback restores original grants");
            BackupVolumes.prepare(record, original, incoming, false);
            check(restored.equals(BackupVolumes.suffix(record, incoming)), "switch back restores imported grants");

            // A discarded inactive tree's inode may be reused for another import.
            BackupVolumes.prepare(record, incoming, original, true);
            String third = BackupVolumes.suffix(record, original);
            check(!third.isEmpty() && !third.equals(restored), "fresh tree cannot inherit discarded grants");
            check(restored.equals(BackupVolumes.suffix(record, incoming)), "fresh stage doesn't change active IDs");
            unknown(record, -1);
            check(third.equals(BackupVolumes.documentSuffix(files)), "reused inode has fresh grant");
            Files.write(map, (original + " -\n" + incoming + " -\n").getBytes("US-ASCII"));
            unknown(record, incoming);
            Files.write(map, (original + " -\ninvalid\n").getBytes("US-ASCII"));
            unknown(record, original);
            Files.write(map, new byte[]{42});
            unknown(record, incoming);
        } finally {
            Files.deleteIfExists(map);
            Files.deleteIfExists(record.toPath().resolve("document-volumes.new"));
            Files.deleteIfExists(home.resolve("saved"));
            Files.deleteIfExists(a);
            Files.deleteIfExists(b);
            Files.delete(b.getParent());
            Files.delete(record.toPath());
            Files.delete(a.getParent());
            Files.delete(a.getParent().getParent());
            Files.delete(home);
        }
        System.out.println("BackupVolumesTest passed");
    }

    private static void testReinstall() throws Exception {
        Path home = Files.createTempDirectory("phone-reinstall");
        Path root = home.resolve("root"), stage = home.resolve("root.new");
        File files = home.toFile();
        File folder = BackupVolumes.folder(files);
        Files.createDirectories(stage.resolve("private/var"));
        try {
            BackupVolumes.prepareInstall(files, stage.toFile());
            Files.move(stage, root);
            String first = BackupVolumes.documentSuffix(files);
            check(!first.isEmpty(), "new phone cannot inherit legacy grants");
            // Reuse the exact same inode to model immediate reuse after removal.
            Files.move(root, stage);
            BackupVolumes.prepareInstall(files, stage.toFile());
            Files.move(stage, root);
            String second = BackupVolumes.documentSuffix(files);
            check(!second.isEmpty() && !second.equals(first), "reinstall cannot inherit a grant");
            Path incoming = Files.createDirectories(home.resolve("saved/data"));
            BackupVolumes.prepare(files, incoming.getParent().toFile(), true);
            check(second.equals(BackupVolumes.documentSuffix(files)), "restore keeps installed namespace");
            check(!second.equals(BackupVolumes.suffix(folder, (long)Files.getAttribute(incoming, "unix:ino"))),
                    "restore gives incoming data another namespace");
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(home)) {
                for (Path p : (Iterable<Path>)paths.sorted(java.util.Comparator.reverseOrder())::iterator)
                    Files.delete(p);
            }
        }
    }
}
