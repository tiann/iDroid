// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;

/** The decisions TransferNames makes about names and places: scripts/test-host.sh, CI. */
public final class TransferNamesTest {
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }

    public static void main(String[] args) throws Exception {
        // A display name as a file name: never empty, never a path, never hidden.
        check(TransferNames.safe("holiday.jpg").equals("holiday.jpg"));
        check(TransferNames.safe("a/b.txt").equals("a_b.txt"));
        check(TransferNames.safe("  notes.txt  ").equals("notes.txt"));
        check(TransferNames.safe("").equals("file"));
        check(TransferNames.safe(null).equals("file"));
        check(TransferNames.safe(".nomedia").equals("file"));
        check(TransferNames.safe("  .nomedia").equals("file"));
        check(TransferNames.safe("Photos", "folder").equals("Photos"));
        check(TransferNames.safe(".Photos", "folder").equals("folder"));

        File dir = Files.createTempDirectory("transfer-names-test").toFile();
        // A name taken already gets a free one: an earlier transfer is never overwritten.
        check(TransferNames.free(dir, "a.txt").equals(new File(dir, "a.txt")));
        Files.write(new File(dir, "a.txt").toPath(), "one".getBytes(StandardCharsets.UTF_8));
        check(TransferNames.free(dir, "a.txt").equals(new File(dir, "a 2.txt")));
        Files.write(new File(dir, "a 2.txt").toPath(), "two".getBytes(StandardCharsets.UTF_8));
        check(TransferNames.free(dir, "a.txt").equals(new File(dir, "a 3.txt")));
        Files.write(new File(dir, "noext").toPath(), "x".getBytes(StandardCharsets.UTF_8));
        check(TransferNames.free(dir, "noext").equals(new File(dir, "noext 2")));

        // Two copies of one name at once do not share a temporary file.
        File one = TransferNames.part(dir), two = TransferNames.part(dir);
        check(!one.equals(two));
        check(one.isFile() && two.isFile());
        check(one.getName().startsWith(".") && one.getName().endsWith(".part"));

        // The picker's answer names the tree itself; the folders below it name documents.
        check(TransferNames.treeRoot(Arrays.asList("tree", "primary:Documents")));
        check(!TransferNames.treeRoot(Arrays.asList("tree", "primary:Documents", "document", "primary:Documents/a")));
        check(!TransferNames.treeRoot(Collections.emptyList()));
        check(!TransferNames.treeRoot(Arrays.asList("document", "1")));

        // At a top that has no "On My iPhone", nothing is copied into the firmware root.
        check(!TransferNames.maySendInto(true, true));
        check(TransferNames.maySendInto(true, false));
        check(TransferNames.maySendInto(false, true));

        File[] made = dir.listFiles();
        if (made != null) for (File f : made) check(f.delete());
        check(dir.delete());
        System.out.println("TransferNamesTest: all ok");
    }
}
