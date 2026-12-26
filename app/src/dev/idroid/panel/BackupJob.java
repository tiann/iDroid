// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;

import dev.idroid.panel.BackupAccess.Action;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

/** The installer worker owns one offline operation, independent of Settings recreation. */
final class BackupJob {
    enum Result {
        DONE, FAILED, CANCELLED, NO_SPACE, PENDING_SHARE, UNCHANGED, SWITCH_UNKNOWN, HARD_LINK, LIMIT,
        EXPORT_FAILED, CREATE_FAILED, OUTPUT_FAILED, DIFFERENT_INSTALLATION, CLEANED, CLEANUP_FAILED
    }
    static volatile BackupJob current;
    final Action action;
    final boolean cleanupOnly;
    volatile Result result;
    volatile long bytes;
    volatile boolean finishing;
    private volatile boolean cancelled;
    private volatile Process child;
    private Result failure = Result.FAILED;
    private volatile Closeable document;
    private final CancellationSignal signal = new CancellationSignal();

    private BackupJob(Action action, boolean cleanupOnly) {
        this.action = action;
        this.cleanupOnly = cleanupOnly;
    }

    static BackupStorage storage(Context c) {
        return new BackupStorage(BackupVolumes.folder(c.getFilesDir()));
    }

    static boolean retryCleanup(Context c) {
        return start(c, Action.DISCARD, null, new byte[0], true);
    }

    // Main thread, like the start of DownloadService.
    static boolean start(Context c, Action action, Uri uri, byte[] password) {
        return start(c, action, uri, password, false);
    }

    private static boolean start(Context c, Action action, Uri uri, byte[] password, boolean cleanupOnly) {
        if (!BackupBuild.ENABLED || action == null || action == Action.INSTALL
                || DownloadService.running() || Installer.busy()
                || Device.current(c) != Device.PHONE || !Device.PHONE.installed(c)
                || !BackupAccess.phone.beginBackup(action)) {
            Arrays.fill(password, (byte) 0);
            return false;
        }
        BackupJob job = new BackupJob(action, cleanupOnly);
        current = job;
        try {
            Context app = c.getApplicationContext();
            Installer.enqueue(() -> job.execute(app, uri, password));
            return true;
        } catch (RuntimeException e) {
            job.finish(password, Result.FAILED);
            return false;
        }
    }

    private void execute(Context app, Uri uri, byte[] password) {
        Result outcome = Result.FAILED;
        try {
            outcome = run(app, uri, password);
        } catch (IOException | RuntimeException e) {
            // Neither the provider URI nor guest paths belong in shared logs.
            outcome = failure;
        } finally {
            finish(password, outcome);
            // Roots queried during an operation omit the phone. Refresh after
            // reopening admissions, even if a transfer was cancelled or failed.
            try { IosFiles.rootsChanged(app); } catch (RuntimeException ignored) { }
        }
    }

    private synchronized void finish(byte[] password, Result outcome) {
        Arrays.fill(password, (byte) 0);
        BackupAccess.phone.endBackup();
        result = cancelled ? Result.CANCELLED : outcome;
    }

    synchronized void cancel() {
        if (finishing || result != null || cancelled) return;
        cancelled = true;
        new Thread(() -> {
            Process p = child;
            if (p != null) p.destroyForcibly();
            Closeable file = document;
            if (file != null) try { file.close(); } catch (IOException ignored) { }
            signal.cancel();
        }, "cancel backup").start();
    }

    private synchronized void commit() throws IOException {
        if (cancelled) throw new IOException();
        finishing = true;
    }

    private Result run(Context c, Uri uri, byte[] password) throws IOException {
        BackupStorage storage = storage(c);
        File base = storage.base, incoming = storage.incoming, saved = storage.saved;
        if (cancelled || Device.current(c) != Device.PHONE || !Device.PHONE.installed(c))
            return Result.FAILED;
        // No claimShare can race this check: shares and the entire backup run on
        // the same installer worker. Do not power down the guest needed to finish it.
        if ((action == Action.RESTORE || action == Action.SWAP)
                && new InstallJobs(c.getFilesDir()).hasPendingShares()) return Result.PENDING_SHARE;
        if (!Files.notExists(base.toPath(), LinkOption.NOFOLLOW_LINKS)
                && !Files.isDirectory(base.toPath(), LinkOption.NOFOLLOW_LINKS)) return Result.FAILED;
        if (action == Action.DISCARD) {
            commit();
            failure = Result.CLEANUP_FAILED;
            if (cleanupOnly)
                return storage.cleanup(FirmwareInstall::deleteTree) ? Result.CLEANED : Result.CLEANUP_FAILED;
            return storage.discard(FirmwareInstall::deleteTree) ? Result.DONE : Result.CLEANUP_FAILED;
        }
        if (!action.leavesGuestRunning()) {
            AndroidFolder.stop(Device.PHONE);
            Kernel.offline(c);
            GuestFiles.cancelAppCryptexBackfill(new File(c.getFilesDir(), "root"));
        }
        if (action == Action.SWAP) {
            commit();
            prepareVolumes(c, saved, false);
            return exchange(c);
        }
        if (uri == null || !"content".equals(uri.getScheme()) || uri.getAuthority() == null
                || IosFiles.AUTHORITY.equals(uri.getAuthority())
                || uri.getAuthority().endsWith("@" + IosFiles.AUTHORITY))
            return Result.FAILED;
        boolean exporting = action == Action.EXPORT;
        String mode = exporting ? "export" : action == Action.VERIFY ? "verify" : "stage";
        ProcessBuilder command = worker(c, "backup", mode);
        command.command().addAll(Arrays.asList("-archive", "-"));
        if (action == Action.RESTORE && (!Files.notExists(saved.toPath(), LinkOption.NOFOLLOW_LINKS)
                || !FirmwareInstall.deleteTree(incoming) || !incoming.mkdirs())) return Result.FAILED;
        try {
            if (!exporting) {
                long limit = 1L << 40;
                if (action == Action.RESTORE) {
                    limit = incoming.getUsableSpace() - (256L << 20);
                    if (limit <= 0) return Result.NO_SPACE;
                    command.command().addAll(Arrays.asList("-parent", incoming.getPath()));
                }
                command.command().addAll(Arrays.asList("-max-bytes", Long.toString(limit)));
            }
            transfer(c, command, uri, password, exporting);
            if (action != Action.RESTORE) return Result.DONE;
            File[] stages = incoming.listFiles();
            if (stages == null || stages.length != 1
                    || !Files.notExists(saved.toPath(), LinkOption.NOFOLLOW_LINKS)) return Result.FAILED;
            File stage = stages[0];
            prepareVolumes(c, stage, true);
            if (!stage.renameTo(saved)) return Result.FAILED;
            Result result = exchange(c);
            if (result == Result.DIFFERENT_INSTALLATION) {
                // Only 23 guarantees rejection before exchange. Unpublish this fresh
                // candidate before cleanup. On ambiguous failure saved may be the original.
                failure = result;
                Files.move(saved.toPath(), stage.toPath(), StandardCopyOption.ATOMIC_MOVE);
            }
            return result;
        } finally {
            if (action == Action.RESTORE) FirmwareInstall.deleteTree(incoming);
        }
    }

    private static ProcessBuilder worker(Context c, String... args) {
        ProcessBuilder b = new ProcessBuilder(c.getApplicationInfo().nativeLibraryDir + "/libfwprep.so");
        b.command().addAll(Arrays.asList(args));
        b.command().addAll(Arrays.asList("-root", new File(c.getFilesDir(), "root").getPath()));
        b.environment().put("FWPREP_PARENT", Integer.toString(android.os.Process.myPid()));
        b.redirectError(new File("/dev/null"));
        return b;
    }

    private static void prepareVolumes(Context c, File stage, boolean fresh) throws IOException {
        if (!Files.isDirectory(stage.toPath(), LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Missing saved data");
        BackupVolumes.prepare(c.getFilesDir(), stage, fresh);
    }

    private Result exchange(Context c) throws IOException {
        failure = Result.SWITCH_UNKNOWN;
        BackupStorage.Exchange exchange = new BackupStorage.Exchange(
                new File(c.getFilesDir(), "root/private/var"), new File(storage(c).saved, "data"));
        File devNull = new File("/dev/null");
        Process p = worker(c, "exchange-data").redirectInput(devNull).redirectOutput(devNull).start();
        int status = BackupInput.waitFor(p);
        if (status == 23) return Result.DIFFERENT_INSTALLATION;
        if (status == 0) return Result.DONE;
        switch (exchange.outcome()) {
            case SWITCHED: return Result.DONE;
            case UNCHANGED: return Result.UNCHANGED;
            default: return Result.SWITCH_UNKNOWN;
        }
    }

    private void transfer(Context c, ProcessBuilder command, Uri uri, byte[] password, boolean exporting)
            throws IOException {
        ContentResolver resolver = c.getContentResolver();
        if (exporting) {
            failure = Result.CREATE_FAILED;
            if (cancelled || !DocumentsContract.isTreeUri(uri)) throw new IOException();
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri));
            // Only open a newly created child, never a document chosen for replacement.
            uri = DocumentsContract.createDocument(resolver, parent, "application/octet-stream",
                    "iPhone-" + System.currentTimeMillis() + ".age");
            if (uri == null || !"content".equals(uri.getScheme())
                    || !parent.getAuthority().equals(uri.getAuthority())
                    || DocumentsContract.getDocumentId(parent).equals(DocumentsContract.getDocumentId(uri)))
                throw new IOException();
            failure = Result.OUTPUT_FAILED;
        }
        try {
            stream(resolver, command, uri, password, exporting);
            commit();
        } finally {
            document = null;
            if (exporting && !finishing) {
                // Only the child returned by createDocument is ours to remove.
                try { DocumentsContract.deleteDocument(resolver, uri); }
                catch (IOException | RuntimeException ignored) { }
            }
        }
    }

    private void stream(ContentResolver resolver, ProcessBuilder command, Uri uri, byte[] password,
                        boolean exporting) throws IOException {
        if (cancelled) throw new IOException();
        ParcelFileDescriptor fd = resolver.openFileDescriptor(uri, exporting ? "w" : "r", signal);
        if (fd == null) throw new IOException();
        try (ParcelFileDescriptor opened = fd) {
            document = fd;
            if (cancelled) throw new IOException();
            if (exporting) failure = Result.EXPORT_FAILED;
            Process p = child = command.start();
            try (InputStream stdout = p.getInputStream(); OutputStream stdin = p.getOutputStream()) {
                if (cancelled) throw new IOException();
                stdin.write(password);
                stdin.write('\n');
                Arrays.fill(password, (byte) 0);
                int status;
                if (exporting) {
                    stdin.close();
                    failure = Result.OUTPUT_FAILED;
                    BackupInput.receive(stdout, new ParcelFileDescriptor.AutoCloseOutputStream(fd),
                            () -> cancelled, n -> bytes += n);
                    status = BackupInput.waitFor(p);
                } else {
                    try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
                        status = BackupInput.send(in, p, () -> cancelled, n -> bytes += n);
                    }
                }
                if (status != 0) {
                    if (status == 20) failure = Result.LIMIT;
                    else if (status == 21) failure = Result.HARD_LINK;
                    else if (exporting) failure = Result.EXPORT_FAILED;
                    throw new IOException();
                }
            } finally {
                if (p.isAlive()) { p.destroyForcibly(); BackupInput.waitFor(p); }
                child = null;
            }
        }
    }
}
