// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * What a transfer decides about names and places, with nothing of Android's in it.
 *
 * These are the parts of sending and receiving files that can be wrong without a device to
 * see it on: the name a copied file gets and the one it is held under while its bytes
 * arrive, the id a picked folder's Uri carries, and whether there is anywhere to copy into
 * at all. Kept here, they are one owner each - the picker and "Copy all" ask the same
 * question - and they are tested on a host (tests/host/TransferNamesTest.java).
 */
final class TransferNames {
    /**
     * A display name as a file name here: never empty, never a path, never hidden. iOS's own
     * listings leave a name beginning with a dot out, so a hidden file of Android's would
     * arrive unseen.
     */
    static String safe(String name) { return safe(name, "file"); }

    /** As above, for a folder: the name a nameless or hidden one takes instead. */
    static String safe(String name, String fallback) {
        String s = name == null ? "" : name.trim().replace('/', '_');
        return s.isEmpty() || s.startsWith(".") ? fallback : s;
    }

    /**
     * A new file of that name in the directory, made here and empty, so that no other copy
     * arriving at the same time can take the name too: the making is what takes it, not a
     * look followed by a later rename. The caller fills it and renames onto a name of its
     * own choosing only if it must.
     */
    static File reserve(File dir, String name) throws IOException {
        for (String candidate : candidates(safe(name)))
            if (new File(dir, candidate).createNewFile()) return new File(dir, candidate);
        throw new IOException("cannot make a file in " + dir);
    }

    /**
     * A new directory of that name in the directory, for an imported folder. Made, not
     * looked up: two folders of a picked tree whose names only look alike after being made
     * into file names ("a/b" and "a_b") get one directory each, instead of the second one's
     * files landing in the first's.
     */
    static File mkdir(File dir, String name) throws IOException {
        for (String candidate : candidates(safe(name, "folder")))
            if (new File(dir, candidate).mkdir()) return new File(dir, candidate);
        throw new IOException("cannot make a directory in " + dir);
    }

    /** `name`, then `base 2.ext`, `base 3.ext`, ... - the names a new entry is tried under. */
    private static java.util.List<String> candidates(String clean) {
        java.util.List<String> out = new java.util.ArrayList<>();
        int dot = clean.lastIndexOf('.');
        String base = dot > 0 ? clean.substring(0, dot) : clean;
        String ext = dot > 0 ? clean.substring(dot) : "";
        for (int i = 1; i < 1000; ++i) out.add(i == 1 ? clean : base + " " + i + ext);
        out.add(base + " " + System.currentTimeMillis() + ext);
        return out;
    }

    /**
     * A file of its own in the directory, for bytes still arriving. Android makes the name,
     * so two copies of one name at once never share it, and the dot at its front keeps it
     * out of what the list shows.
     */
    static File part(File dir) throws IOException {
        return File.createTempFile(".import-", ".part", dir);
    }

    /**
     * Whether a picked Uri names the tree itself - content://authority/tree/ID - rather than
     * one document of it - content://authority/tree/ID/document/ID2. The two carry their id
     * in different places, and DocumentsContract.getDocumentId refuses the first, which is
     * what made every folder import fail before it copied anything.
     */
    static boolean treeRoot(List<String> pathSegments) {
        return pathSegments.size() == 2 && "tree".equals(pathSegments.get(0));
    }

    /**
     * Whether a copy into the folder shown may start. At the top with no "On My iPhone" the
     * list shows the firmware root only because there is no Files container to open; a copy
     * sent there is somewhere iOS shows nothing. A place the user went to themselves is not
     * that: the picker's destination is one they asked for, whatever it is.
     */
    static boolean maySendInto(boolean atTop, boolean missingFiles, boolean chosen) {
        return !(atTop && missingFiles && !chosen);
    }
}
