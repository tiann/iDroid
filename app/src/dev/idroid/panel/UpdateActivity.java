// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.ProgressBar;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** User-initiated self-update, shared by the launch offer and Settings. */
public final class UpdateActivity extends Activity {
    private static final String RESULT = "dev.idroid.panel.UPDATE_RESULT";
    private static final String REOPEN = "reopen-after-update";
    private static final int ACCESS = 1, NOTICE = 217;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private AlertDialog dialog;
    private Future<?> job;
    private String version, page;
    private UpdateApk apk;
    private boolean waiting;

    static void start(Activity a, UpdateCheck.Release r) {
        a.startActivity(new Intent(a, UpdateActivity.class)
                .putExtra("version", r.version).putExtra("page", r.page)
                .putExtra("url", r.apk.url).putExtra("size", r.apk.size).putExtra("hash", r.apk.sha256));
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent i = getIntent();
        version = i.getStringExtra("version");
        page = i.getStringExtra("page");
        if (RESULT.equals(i.getAction())) {
            result(i);
            return;
        }
        apk = new UpdateApk(i.getStringExtra("url"), i.getLongExtra("size", 0), i.getStringExtra("hash"));
        waiting = state != null && state.getBoolean("waiting");
        if (version.equals(UpdateCheck.currentVersion(this))) reopen();
        else if (!waiting) download();
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (RESULT.equals(i.getAction())) result(i);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("waiting", waiting);
        super.onSaveInstanceState(state);
    }

    @Override protected void onDestroy() {
        if (job != null) job.cancel(true);
        if (dialog != null) dialog.dismiss();
        super.onDestroy();
    }

    private void cancel() {
        if (job != null) job.cancel(true);
        finish();
    }

    private AlertDialog.Builder card() {
        if (dialog != null) dialog.dismiss();
        return new AlertDialog.Builder(this, R.style.Idroid_Dialog)
                .setTitle("iDroid " + version)
                .setOnCancelListener(d -> cancel())
                .setNegativeButton(android.R.string.cancel, (d, w) -> cancel());
    }

    private void failed(int message) {
        AlertDialog.Builder b = card().setMessage(message);
        if (apk != null && message != R.string.update_invalid)
            b.setPositiveButton(R.string.update_retry, (d, w) -> download());
        b.setNeutralButton(R.string.update_page, (d, w) -> {
            UpdateCheck.open(this, page);
            finish();
        });
        dialog = b.show();
    }

    private void download() {
        ProgressBar progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        progress.setPadding(pad, 0, pad, pad / 2);
        dialog = card().setMessage(R.string.update_downloading).setView(progress).show();
        job = WORKER.submit(() -> {
            try {
                File file = apk.download(new File(getCacheDir(), "updates"), p -> runOnUiThread(() -> {
                    if (!isDestroyed() && !isFinishing()) {
                        progress.setProgress(p);
                        dialog.setMessage(p == 100 ? getString(R.string.update_verifying)
                                : getString(R.string.update_progress, p));
                    }
                }));
                verify(file);
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    String message = getString(R.string.update_ready);
                    if (!getPackageManager().canRequestPackageInstalls())
                        message += "\n\n" + getString(R.string.update_access);
                    dialog = card().setMessage(message)
                            .setPositiveButton(R.string.update_install, (d, w) -> requestInstall()).show();
                });
            } catch (Exception e) {
                int message = e instanceof UpdateApk.Invalid ? R.string.update_invalid : R.string.update_download_failed;
                runOnUiThread(() -> { if (!isDestroyed() && !isFinishing()) failed(message); });
            }
        });
    }

    // Check the current signers, not just a shared signing ancestor. The package installer
    // independently verifies the APK and enforces its update rules at commit.
    private void verify(File file) throws PackageManager.NameNotFoundException, UpdateApk.Invalid {
        PackageManager pm = getPackageManager();
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo have = pm.getPackageInfo(getPackageName(), flags);
        PackageInfo next = pm.getPackageArchiveInfo(file.getPath(), flags);
        if (!matches(have, next, version)) {
            file.delete();
            throw new UpdateApk.Invalid();
        }
    }

    static boolean matches(PackageInfo have, PackageInfo next, String version) {
        Signature[] installed = signers(have);
        return next != null && have.packageName.equals(next.packageName) && version.equals(next.versionName)
                && code(next) > code(have) && installed != null && installed.length > 0
                && Arrays.equals(installed, signers(next));
    }

    private static long code(PackageInfo p) {
        return Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode;
    }

    private static Signature[] signers(PackageInfo p) {
        if (Build.VERSION.SDK_INT < 28) return p.signatures;
        return p.signingInfo == null ? null : p.signingInfo.getApkContentsSigners();
    }

    private void requestInstall() {
        if (getPackageManager().canRequestPackageInstalls()) {
            install();
            return;
        }
        try {
            waiting = true;
            startActivityForResult(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName())), ACCESS);
        } catch (RuntimeException e) {
            waiting = false;
            failed(R.string.update_access);
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != ACCESS || !waiting) return;
        waiting = false;
        if (getPackageManager().canRequestPackageInstalls()) install();
        else failed(R.string.update_access);
    }

    private void install() {
        dialog = card().setMessage(R.string.update_installing).show();
        job = WORKER.submit(() -> {
            try {
                // The cache may have been evicted, or the installed app changed, in Settings.
                File file = apk.verified(new File(getCacheDir(), "updates"));
                verify(file);
                stage(file);
            } catch (Exception e) {
                runOnUiThread(() -> { if (!isDestroyed() && !isFinishing()) failed(R.string.update_install_failed); });
            }
        });
    }

    private void stage(File file) throws IOException {
        PackageInstaller installer = getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(getPackageName());
        params.setSize(apk.size);
        int id = installer.createSession(params);
        boolean committed = false;
        try (PackageInstaller.Session session = installer.openSession(id)) {
            try (FileInputStream in = new FileInputStream(file);
                 OutputStream out = session.openWrite("base.apk", 0, apk.size)) {
                byte[] b = new byte[65536];
                for (int n; (n = in.read(b)) != -1; ) {
                    if (Thread.currentThread().isInterrupted()) return;
                    out.write(b, 0, n);
                }
                session.fsync(out);
            }
            // Explicit, private activity. Android fills in the status and the confirmation
            // intent, so this PendingIntent must be mutable and can be delivered twice.
            Intent response = new Intent(this, UpdateActivity.class).setAction(RESULT)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("version", version).putExtra("page", page);
            int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            PendingIntent callback = PendingIntent.getActivity(this, id, response, flags);
            if (Thread.currentThread().isInterrupted()) return;
            getSharedPreferences("update", MODE_PRIVATE).edit().putString(REOPEN, version).commit();
            if (Thread.currentThread().isInterrupted()) return;
            session.commit(callback.getIntentSender());
            committed = true;
            file.delete();
        } finally {
            if (!committed) {
                opened(this);
                installer.abandonSession(id);
            }
        }
    }

    private void result(Intent i) {
        int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                try {
                    startActivity(confirm);
                    finish();  // The final status arrives separately, even after a process restart.
                    return;
                } catch (RuntimeException ignored) {}
            }
        }
        if (status == PackageInstaller.STATUS_SUCCESS) {
            reopen();
        } else {
            opened(this);
            if (status == PackageInstaller.STATUS_FAILURE_ABORTED) finish();
            else failed(R.string.update_install_failed);
        }
    }

    private void reopen() {
        opened(this);
        startActivity(Intent.makeRestartActivityTask(new android.content.ComponentName(this, MainActivity.class)));
        finish();
    }

    static void opened(Context c) {
        if (!c.getSharedPreferences("update", MODE_PRIVATE).contains(REOPEN)) return;
        c.getSharedPreferences("update", MODE_PRIVATE).edit().remove(REOPEN).apply();
        c.getSystemService(NotificationManager.class).cancel(NOTICE);
    }

    /** Android can discard the installing process or decline a background activity launch.
     * Offer a tap back into the app only for a replacement the user requested here. */
    public static final class Replaced extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent intent) {
            if (!Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) return;
            if (!UpdateCheck.currentVersion(c).equals(
                    c.getSharedPreferences("update", MODE_PRIVATE).getString(REOPEN, null))) return;
            NotificationManager nm = c.getSystemService(NotificationManager.class);
            if (!nm.areNotificationsEnabled()) return;
            String channel = "updates";
            nm.createNotificationChannel(new NotificationChannel(channel, c.getString(R.string.settings_update),
                    NotificationManager.IMPORTANCE_DEFAULT));
            PendingIntent open = PendingIntent.getActivity(c, 0, new Intent(c, MainActivity.class),
                    PendingIntent.FLAG_IMMUTABLE);
            nm.notify(NOTICE, new Notification.Builder(c, channel)
                    .setSmallIcon(R.drawable.ic_launcher_monochrome)
                    .setContentTitle(c.getString(R.string.update_installed, UpdateCheck.currentVersion(c)))
                    .setContentText(c.getString(R.string.update_open))
                    .setAutoCancel(true).setContentIntent(open).build());
        }
    }
}
