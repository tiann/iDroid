// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.AlertDialog;
import android.content.Context;
import android.util.Log;
import android.widget.Toast;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;

/** Remove an inactive installation without booting it or shutting down the active guest. */
final class RemoveSystem {
    private static boolean busy; // main thread

    private static void message(Context c, int id) {
        Toast.makeText(c, id, Toast.LENGTH_LONG).show();
    }

    static void choose(SettingsActivity a) {
        if (busy) { message(a, R.string.remove_working); return; }
        if (DownloadService.running()) { message(a, R.string.settings_device_busy); return; }
        ArrayList<String> names = new ArrayList<>();
        ArrayList<Device> devices = new ArrayList<>();
        ArrayList<Boolean> retries = new ArrayList<>();
        for (Device d : Device.listed()) {
            boolean pending = SystemFiles.pending(d.location(a));
            if (!pending && !d.installed(a) && !SystemFiles.interrupted(d.location(a))) continue;
            int suffix = pending ? R.string.remove_retry : d == Device.current(a)
                    ? R.string.settings_device_current : 0;
            names.add(d.name + " · " + d.system + (suffix == 0 ? "" : " · " + a.getString(suffix)));
            devices.add(d);
            retries.add(pending);
        }
        if (devices.isEmpty()) { message(a, R.string.remove_none); return; }
        new AlertDialog.Builder(a).setTitle(R.string.remove_system)
                .setItems(names.toArray(new String[0]), (dialog, which) -> {
                    Device d = devices.get(which);
                    confirm(a, d, retries.get(which));
                })
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private static void confirm(SettingsActivity a, Device d, boolean retry) {
        if (!retry && d == Device.current(a)) {
            new AlertDialog.Builder(a).setTitle(d.name)
                    .setMessage(R.string.remove_switch_first)
                    .setPositiveButton(android.R.string.ok, null).show();
            return;
        }
        new AlertDialog.Builder(a)
                .setTitle(a.getString(retry ? R.string.remove_retry_title : R.string.remove_title, d.name))
                .setMessage(a.getString(retry ? R.string.remove_retry_detail : R.string.remove_warning,
                        d.system + " " + d.version))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(retry ? R.string.remove_retry : R.string.remove_confirm,
                        (dialog, which) -> remove(a, d, retry)).show();
    }

    private static void remove(SettingsActivity a, Device d, boolean retry) {
        Context app = a.getApplicationContext();
        if (busy) { message(a, R.string.remove_working); return; }
        if (DownloadService.running()) { message(a, R.string.settings_device_busy); return; }
        busy = true;
        message(a, R.string.remove_working);
        // 与 IPA 解包共用队列。用户确认后可能已切换设备，须在真正执行时再次核对。
        Installer.afterInstalls(() -> {
            int result;
            try {
                Path old;
                synchronized (Kernel.class) {
                    if (DownloadService.running() || (!retry && Device.current(app) == d))
                        throw new IOException("Device selection or firmware task changed");
                    old = retry ? SystemFiles.trash(d.location(app)) : SystemFiles.detach(d.location(app));
                }
                SystemFiles.purge(old);
                result = retry ? R.string.remove_cleaned : R.string.remove_done;
            } catch (IOException | RuntimeException e) {
                Log.w("iDroid", "Could not remove " + d.model, e);
                result = R.string.remove_failed;
            }
            int notice = result;
            a.runOnUiThread(() -> {
                busy = false;
                message(app, notice);
                if (!a.isDestroyed() && !a.isFinishing()) a.refreshDevices();
            });
        });
    }
}
