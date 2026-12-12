// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.res.Configuration;
import android.os.LocaleList;

/** Puts a screen into the language the settings' choice names. */
final class LangSwitch {
    private LangSwitch() {}

    /**
     * The context a screen is made in: one whose configuration carries the chosen language,
     * or the phone's own when that is the choice. Called from each activity's
     * attachBaseContext, before its onCreate, so that every string it reads is the chosen
     * language's from the first.
     */
    static Context wrap(Context base) {
        String stored = base.getSharedPreferences("panel", Context.MODE_PRIVATE)
                .getString(Lang.KEY, Lang.SYSTEM);
        java.util.Locale locale = Lang.localeOf(stored);
        if (locale == null) return base;
        Configuration config = new Configuration(base.getResources().getConfiguration());
        config.setLocale(locale);
        config.setLocales(new LocaleList(locale));
        return base.createConfigurationContext(config);
    }

    /**
     * The application context, in the language chosen now. For a string made outside a screen -
     * an installer's status, a report - where the choice may have been made after the process
     * started, so the context the process was made with is not the one to ask.
     */
    static Context app(Context c) {
        Context app = c.getApplicationContext();
        return wrap(app != null ? app : c);
    }
}
