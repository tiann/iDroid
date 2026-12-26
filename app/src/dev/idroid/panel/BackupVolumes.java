// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Host-only document namespaces for the two Data directories exchanged on the same filesystem.
 * An inode identifies the two live directories, never a permanent grant: a fresh stage always
 * receives a new namespace, even when the filesystem reuses a discarded directory's inode. */
final class BackupVolumes {
    private static final String LEGACY = "-";

    private static final Pattern ROW = Pattern.compile(
            "(-?[1-9][0-9]*) (-|[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12})");

    static File folder(File filesDir) { return new File(filesDir, "iphone-backup"); }

    private static long inode(File dir) throws IOException {
        try {
            Map<String, Object> attrs = Files.readAttributes(dir.toPath(),
                    "unix:ino,isDirectory", LinkOption.NOFOLLOW_LINKS);
            if (!Boolean.TRUE.equals(attrs.get("isDirectory")) || !(attrs.get("ino") instanceof Long))
                throw new IOException("Not a Data directory");
            return (long) attrs.get("ino");
        } catch (UnsupportedOperationException | IllegalArgumentException e) {
            throw new IOException("Data inode unavailable", e);
        }
    }

    private static long activeInode(File filesDir) throws IOException {
        return inode(new File(filesDir, "root/private/var"));
    }

    static String documentSuffix(File filesDir) throws IOException {
        File folder = folder(filesDir);
        if (Files.notExists(folder.toPath(), LinkOption.NOFOLLOW_LINKS)) return "";
        return suffix(folder, activeInode(filesDir));
    }

    static void prepare(File filesDir, File stage, boolean fresh) throws IOException {
        prepare(folder(filesDir), activeInode(filesDir), inode(new File(stage, "data")), fresh);
    }

    // The guest root is about to be published by FirmwareInstall. The same
    // document path in a new installation must never inherit an old URI grant,
    // even when a removed root's inode was recycled.
    static void prepareInstall(File filesDir, File staging) throws IOException {
        File folder = folder(filesDir);
        Files.createDirectories(folder.toPath());
        long fresh = inode(new File(staging, "private/var"));
        File active = new File(filesDir, "root/private/var");
        if (Files.notExists(active.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            publish(folder, fresh + " " + UUID.randomUUID() + "\n");
        } else {
            prepare(folder, inode(active), fresh, true);
        }
    }

    private static File record(File folder) { return new File(folder, "document-volumes"); }

    private static String namespace(File record, long inode) throws IOException {
        List<String> rows = Files.readAllLines(record.toPath(), StandardCharsets.US_ASCII);
        if (rows.size() == 1) {
            Matcher row = ROW.matcher(rows.get(0));
            if (row.matches() && !LEGACY.equals(row.group(2)) && row.group(1).equals(Long.toString(inode)))
                return row.group(2);
        } else if (rows.size() == 2) {
            Matcher a = ROW.matcher(rows.get(0)), b = ROW.matcher(rows.get(1));
            if (a.matches() && b.matches() && !a.group(1).equals(b.group(1)) && !a.group(2).equals(b.group(2))) {
                if (a.group(1).equals(Long.toString(inode))) return a.group(2);
                if (b.group(1).equals(Long.toString(inode))) return b.group(2);
            }
        }
        throw new IOException("Unknown iPhone document volume");
    }

    static String suffix(File folder, long active) throws IOException {
        File record = record(folder);
        if (Files.notExists(record.toPath(), LinkOption.NOFOLLOW_LINKS)) return "";
        String id = namespace(record, active);
        return LEGACY.equals(id) ? "" : "@" + id;
    }

    // Publish both identities before either directory can become active. A crash on
    // either side of the atomic exchange does not require a separate commit or an undo.
    static void prepare(File folder, long active, long incoming, boolean fresh) throws IOException {
        if (active == incoming) throw new IOException("Identical iPhone document volumes");
        File record = record(folder);
        boolean first = Files.notExists(record.toPath(), LinkOption.NOFOLLOW_LINKS);
        String current = first ? LEGACY : namespace(record, active);
        if (!first && !fresh) {
            namespace(record, incoming); // both sides of an earlier exchange remain known
            return;
        }
        publish(folder, active + " " + current + "\n" + incoming + " " + UUID.randomUUID() + "\n");
    }

    private static void publish(File folder, String rows) throws IOException {
        File tmp = new File(folder, "document-volumes.new");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(rows.getBytes(StandardCharsets.US_ASCII));
            out.getFD().sync();
        }
        Files.move(tmp.toPath(), record(folder).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        try (FileChannel dir = FileChannel.open(folder.toPath(), StandardOpenOption.READ)) { dir.force(true); }
    }

    private BackupVolumes() { }
}
