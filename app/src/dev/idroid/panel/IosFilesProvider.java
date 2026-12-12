// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * iOS's file system to Android's Storage Access Framework: what a file manager, Android's own
 * Files, or any app's open/save dialog sees as a storage volume called iOS.
 *
 * The tree it offers is the guest's root (IosFiles.root): the same files iOS's Files app reads,
 * so a photo dropped here is in iOS's Camera Roll's folder and one taken there can be opened
 * from Android. Writes go through the firmware's links (its /var is private/var) and are refused
 * outside the root.
 *
 * This is the way files cross over without the app: Android's document picker mounts the
 * provider, so "Copy to iOS" or "Save to iOS" works from any app that has one, and a file
 * manager copies a whole folder across in either direction.
 */
public final class IosFilesProvider extends DocumentsProvider {
    static final String AUTHORITY = "dev.idroid.panel.iosfiles";
    private static final String ROOT_ID = "ios";
    private static final String[] DEFAULT_ROOT = {
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS,
            Root.COLUMN_AVAILABLE_BYTES,
    };
    private static final String[] DEFAULT_DOC = {
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
    };

    @Override
    public boolean onCreate() {
        return true;
    }

    // ---- roots ----

    @Override
    public Cursor queryRoots(String[] projection) {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : DEFAULT_ROOT);
        File root = IosFiles.root(getContext());
        if (!root.isDirectory()) return c;
        MatrixCursor.RowBuilder row = c.newRow();
        for (String col : c.getColumnNames()) {
            switch (col) {
                case Root.COLUMN_ROOT_ID: row.add(ROOT_ID); break;
                case Root.COLUMN_DOCUMENT_ID: row.add("/"); break;
                case Root.COLUMN_TITLE: row.add(getContext().getString(R.string.transfer_root_title)); break;
                case Root.COLUMN_SUMMARY: row.add(getContext().getString(R.string.transfer_root_summary)); break;
                case Root.COLUMN_FLAGS:
                    row.add(Root.FLAG_LOCAL_ONLY | Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_IS_CHILD);
                    break;
                case Root.COLUMN_AVAILABLE_BYTES: row.add(root.getUsableSpace()); break;
                case Root.COLUMN_ICON: row.add(R.drawable.ic_launcher_monochrome); break;
                default: row.add(null); break;
            }
        }
        return c;
    }

    // ---- documents ----

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : DEFAULT_DOC);
        include(c, file(documentId));
        return c;
    }

    @Override
    public Cursor queryChildDocuments(String parentId, String[] projection, String sortOrder)
            throws FileNotFoundException {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : DEFAULT_DOC);
        File dir = file(parentId);
        File[] children = dir.listFiles();
        if (children == null) throw new FileNotFoundException(parentId);
        java.util.Arrays.sort(children, (a, b) -> {
            boolean da = a.isDirectory(), db = b.isDirectory();
            if (da != db) return da ? -1 : 1;
            return a.getName().compareToIgnoreCase(b.getName());
        });
        for (File f : children) {
            // The firmware's own dot files (its .DS_Store and the like) are not the user's, and
            // a .part is a copy still being written.
            if (f.getName().startsWith(".") || f.getName().endsWith(".part")) continue;
            include(c, f);
        }
        return c;
    }

    @Override
    public Cursor querySearchDocuments(String rootId, String query, String[] projection) {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : DEFAULT_DOC);
        return c;  // searching the firmware's tree is not offered: it sorts nothing of its own
    }

    @Override
    public boolean isChildDocument(String parentId, String documentId) {
        File parent = IosFiles.resolve(getContext(), parentId);
        File child = IosFiles.resolve(getContext(), documentId);
        if (parent == null || child == null) return false;
        String p = parent.getPath(), q = child.getPath();
        return q.equals(p) || q.startsWith(p.endsWith(File.separator) ? p : p + File.separator);
    }

    @Override
    public String getDocumentType(String documentId) throws FileNotFoundException {
        return type(file(documentId));
    }

    @Override
    public ParcelFileDescriptor openDocument(String documentId, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        File f = file(documentId);
        int flags;
        if ("r".equals(mode)) flags = ParcelFileDescriptor.MODE_READ_ONLY;
        else if ("w".equals(mode) || "wt".equals(mode)) flags = ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE;
        else if ("rw".equals(mode)) flags = ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE;
        else if ("rwt".equals(mode)) flags = ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE;
        else throw new IllegalArgumentException("mode " + mode);
        try {
            return ParcelFileDescriptor.open(f, flags);
        } catch (FileNotFoundException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new FileNotFoundException(String.valueOf(e));
        }
    }

    @Override
    public String createDocument(String parentId, String mimeType, String displayName)
            throws FileNotFoundException {
        File dir = file(parentId);
        if (!dir.isDirectory()) throw new FileNotFoundException(parentId);
        if (displayName == null || displayName.isEmpty()) displayName = "file";
        File f = IosFiles.free(dir, displayName.replace('/', '_'));
        try {
            if (Document.MIME_TYPE_DIR.equals(mimeType)) {
                if (!f.mkdir()) throw new FileNotFoundException(String.valueOf(f));
            } else if (!f.createNewFile()) {
                throw new FileNotFoundException(String.valueOf(f));
            }
        } catch (IOException e) {
            throw new FileNotFoundException(String.valueOf(e));
        }
        // Android's own apps write as their own user; the guest reads it as the app's (ikernel
        // is this process), so the file is left readable for the rest of the tree's writers.
        f.setReadable(true, false);
        f.setWritable(true, false);
        return guestId(f);
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        File f = file(documentId);
        // A directory goes only where it is empty, as the firmware's own unlink/rmdir does.
        if (!f.delete()) throw new FileNotFoundException(documentId);
    }

    @Override
    public String renameDocument(String documentId, String displayName) throws FileNotFoundException {
        File f = file(documentId);
        if (f.getParentFile() == null) throw new FileNotFoundException(documentId);
        File to = IosFiles.free(f.getParentFile(), displayName.replace('/', '_'));
        if (!f.renameTo(to)) throw new FileNotFoundException(documentId);
        return guestId(to);
    }

    // ---- the root's files ----

    /** The file a document id names; "root" and "/" are the root. */
    private File file(String documentId) throws FileNotFoundException {
        File f = IosFiles.resolve(getContext(), documentId);
        if (f == null) throw new FileNotFoundException(documentId);
        return f;
    }

    private String guestId(File f) throws FileNotFoundException {
        String id = IosFiles.guestPath(getContext(), f);
        if (id == null) throw new FileNotFoundException(String.valueOf(f));
        return id;
    }

    private void include(MatrixCursor c, File f) {
        String id;
        try {
            id = guestId(f);
        } catch (FileNotFoundException e) {
            return;
        }
        MatrixCursor.RowBuilder row = c.newRow();
        for (String col : c.getColumnNames()) {
            switch (col) {
                case Document.COLUMN_DOCUMENT_ID: row.add(id); break;
                case Document.COLUMN_DISPLAY_NAME:
                    row.add(id.equals("/") ? getContext().getString(R.string.transfer_root_title) : f.getName());
                    break;
                case Document.COLUMN_MIME_TYPE: row.add(type(f)); break;
                case Document.COLUMN_SIZE: row.add(f.isDirectory() ? null : f.length()); break;
                case Document.COLUMN_LAST_MODIFIED: row.add(f.lastModified()); break;
                case Document.COLUMN_FLAGS: {
                    int flags = 0;
                    if (f.isDirectory()) flags |= Document.FLAG_DIR_SUPPORTS_CREATE;
                    else flags |= Document.FLAG_SUPPORTS_WRITE;
                    if (f.canWrite()) flags |= Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME;
                    row.add(flags);
                    break;
                }
                case Document.COLUMN_SUMMARY: row.add(null); break;
                default: row.add(null); break;
            }
        }
    }

    private static String type(File f) {
        if (f.isDirectory()) return Document.MIME_TYPE_DIR;
        String name = f.getName();
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        return mime == null ? "application/octet-stream" : mime;
    }
}
