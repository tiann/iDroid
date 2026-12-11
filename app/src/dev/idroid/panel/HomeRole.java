// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.role.RoleManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

/**
 * Whether iDroid is the home app — what the Home button and the swipe up open — and offering it
 * as one. That is opt-in: the manifest's .HomeAlias is the only home activity, and it starts
 * disabled, so iDroid is not in the home chooser until the settings ask for it (a role is only
 * given to an app that offers as one, so the alias is enabled just before the request).
 */
public final class HomeRole {
    /** The result of the role request (HomeRole.request), if the system shows a dialog for it. */
    public static final int REQUEST = 0x484F4D45;  // HOME
    private static final String TAG = "iDroidHome";

    private HomeRole() {
    }

    /** Whether iDroid is the home app now. */
    public static boolean isDefault(Context context) {
        if (Build.VERSION.SDK_INT >= 29) {
            RoleManager roles = context.getSystemService(RoleManager.class);
            return roles != null && roles.isRoleHeld(RoleManager.ROLE_HOME);
        }
        // Before 29 there are no roles: the app a home press opens is the answer.
        android.content.pm.ResolveInfo info = context.getPackageManager()
                .resolveActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0);
        return info != null && info.activityInfo != null
                && context.getPackageName().equals(info.activityInfo.packageName);
    }

    /** The component that is the home activity (app/AndroidManifest.xml: .HomeAlias). */
    private static ComponentName alias(Context context) {
        return new ComponentName(context.getPackageName(), context.getPackageName() + ".HomeAlias");
    }

    /** Whether iDroid offers as a home app: the alias is enabled. */
    public static boolean offered(Context context) {
        return context.getPackageManager().getComponentEnabledSetting(alias(context))
                == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
    }

    /** Offers iDroid as a home app, or withdraws it so the Android launcher has home back. */
    public static void offer(Context context, boolean yes) {
        context.getPackageManager().setComponentEnabledSetting(alias(context),
                yes ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                        : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP);
    }

    /** The system's page for choosing the home app: the role request, or Home settings before 29. */
    public static Intent request(Context context) {
        if (Build.VERSION.SDK_INT >= 29) {
            RoleManager roles = context.getSystemService(RoleManager.class);
            if (roles != null && roles.isRoleAvailable(RoleManager.ROLE_HOME))
                return roles.createRequestRoleIntent(RoleManager.ROLE_HOME);
        }
        return new Intent(Settings.ACTION_HOME_SETTINGS);
    }

    /**
     * The settings' row: held, it opens the page where another home app is chosen; not held, iDroid
     * offers as one and asks. Nothing is made the home app without the user saying yes to the
     * system's own question.
     */
    public static void ask(Activity activity) {
        if (isDefault(activity)) {
            start(activity, new Intent(Settings.ACTION_HOME_SETTINGS));
            return;
        }
        offer(activity, true);
        try {
            activity.startActivityForResult(request(activity), REQUEST);
        } catch (ActivityNotFoundException | SecurityException e) {
            Log.w(TAG, "no page to choose the home app", e);
            offer(activity, false);
        }
    }

    /** An intent that opens a system page, or nothing if this device has none. */
    private static void start(Activity activity, Intent intent) {
        try {
            activity.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "no page to choose the home app", e);
        }
    }

    /** A launch after the role was given: an alias that was disabled has not offered since. */
    public static void sync(Context context) {
        if (isDefault(context) && !offered(context)) offer(context, true);
    }
}
