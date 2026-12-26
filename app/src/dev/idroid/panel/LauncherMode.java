// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

/**
 * Home (launcher) mode: Android can be told that iDroid is its Home app, so that Home returns to
 * the iOS running here instead of another launcher. The manifest declares the Home activity
 * (HomeActivity, which brings the panel forward) disabled; this class keeps it in step with the
 * setting (Settings → Navigation and input) and opens Android's own home-app picker, which is
 * where iDroid is chosen and the way back out.
 *
 * Nothing here makes iDroid Home by itself: the Home activity only offers it, and the user
 * picks in Android's picker. The running notification carries the same picker as an action, so that the
 * way out is reachable while iOS is on the screen, and Android's Settings reach it if iDroid is
 * gone altogether.
 */
final class LauncherMode {
    /** The setting, in the "panel" preferences: iDroid may be Android's Home app. */
    static final String PREF = "launcher-home";
    private static final String PREFS = "panel";
    private static final int PICKER = 1;  // the notification's request code

    private LauncherMode() {
    }

    private static ComponentName home(Context c) {
        return new ComponentName(c.getPackageName(), LauncherHome.HOME);
    }

    /**
     * Whether the setting applies here: a phone, in the process that shows it. The watch's Home
     * is the phone's, and the setting is offered for the phone only.
     */
    static boolean applies(Context c) {
        // With no system installed the row is not offered and this is false, so launcher mode
        // cannot leave a phone whose Home screen can only ask for a download.
        return !WatchActivity.companion && Device.current(c) == Device.PHONE
                && Device.PHONE.installed(c);
    }

    static boolean wanted(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF, false);
    }

    /** Whether the Home activity belongs enabled now: the setting, where it applies. */
    static boolean enabled(Context c) {
        return LauncherHome.homeEnabled(wanted(c), applies(c));
    }

    /** Turns the setting on or off, and the Home activity with it. */
    static void set(Context c, boolean on) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(PREF, on).apply();
        setHome(c, LauncherHome.homeEnabled(on, applies(c)));
    }

    /**
     * A start of the panel, which may be Android asking for its Home screen. The Home activity
     * follows the setting on every start, including a system switched away from the phone, which
     * takes it away here; where it answered for a setting that is off, it is taken away and the
     * picker shown, rather than leave the phone on an app that no longer wants to be Home.
     */
    static void started(Activity a, Intent intent) {
        if (WatchActivity.companion) return;  // the watch's process has no Home of its own
        boolean on = enabled(a);
        // Read before the Home activity goes: withdrawing it while iDroid is Home leaves the phone
        // without a Home app, and the user has to be shown Android's picker.
        boolean wasHome = !on && isHome(a);
        setHome(a, on);
        boolean home = intent != null && LauncherHome.isHomeStart(intent.getAction(),
                intent.hasCategory(LauncherHome.CATEGORY_HOME));
        if (LauncherHome.pickerOnStart(on, home, wasHome)) picker(a);
    }

    /**
     * The same for a change made inside the app that takes the setting's ground away, where no
     * start of the panel follows: the installed system deleted. The Home activity needs that system
     * (applies), so it may not outlive it and wait for the next start to go; a phone left
     * without a Home app is shown Android's picker here, as on a start.
     */
    static void recheck(Activity a) {
        if (WatchActivity.companion) return;
        boolean on = enabled(a);
        boolean wasHome = !on && isHome(a);
        setHome(a, on);
        if (LauncherHome.pickerOnStart(on, false, wasHome)) picker(a);
    }

    private static void setHome(Context c, boolean on) {
        ComponentName component = home(c);
        PackageManager pm = c.getPackageManager();
        // The manifest declares the Home activity disabled, so one never set is off.
        boolean now = pm.getComponentEnabledSetting(component) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        if (now == on) return;
        try {
            pm.setComponentEnabledSetting(component, on ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                            : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP);
        } catch (RuntimeException e) {
            Log.w("iDroid", "cannot " + (on ? "enable" : "disable") + " the Home Home activity", e);
        }
    }

    /** Whether iDroid is the Home app Android starts now. */
    static boolean isHome(Context c) {
        ComponentName home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .resolveActivity(c.getPackageManager());
        return home != null && c.getPackageName().equals(home.getPackageName());
    }

    /**
     * Android's own home-app picker: where iDroid is chosen as Home, and where the user goes to
     * leave it. A phone without that page gets Android's Settings, which has it.
     */
    static void picker(Context c) {
        try {
            c.startActivity(pickerIntent(c));
        } catch (RuntimeException e) {
            Toast.makeText(c, R.string.nav_unavailable, Toast.LENGTH_SHORT).show();
        }
    }

    /** The same picker, for the running notification's action. */
    static PendingIntent pickerAction(Context c) {
        return PendingIntent.getActivity(c, PICKER, pickerIntent(c), PendingIntent.FLAG_IMMUTABLE);
    }

    /**
     * The page to open: a PendingIntent cannot fall back once it is made, so the phone is asked
     * here which page it has, rather than finding out when the user taps.
     */
    private static Intent pickerIntent(Context c) {
        Intent picker = new Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (picker.resolveActivity(c.getPackageManager()) != null) return picker;
        return new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }
}
