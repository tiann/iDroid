// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * What a transfer decides about names and places, with nothing of Android's in it.
 *
 * These are the parts of sending and receiving files that can be wrong without a device to
 * see it on: the name a copied file gets, the temporary name its bytes arrive under, the id
 * a picked folder's Uri carries, and whether there is anywhere to copy into at all. Kept
 * here, they are one owner each - the picker and "Copy all" ask the same question - and
 * they are tested on a host (tests/host/TransferNamesTest.java).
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

    /** A name no other file in the directory has, for a new file of that name. */
    static File free(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        String base = name, ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) { base = name.substring(0, dot); ext = name.substring(dot); }
        for (int i = 2; i < 1000; ++i) {
            f = new File(dir, base + " " + i + ext);
            if (!f.exists()) return f;
        }
        return new File(dir, base + " " + System.currentTimeMillis() + ext);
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
     * sent there is somewhere iOS shows nothing. Every way in asks this one.
     */
    static boolean maySendInto(boolean atTop, boolean missingFiles) {
        return !(atTop && missingFiles);
    }
}
