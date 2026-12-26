// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * The three surfaces the performance report can be drawn on. One page, one set of rows, one
 * set of words; only the surface changes, so a reader who prefers one of them still reads the
 * same record.
 *
 * <ul>
 *   <li>{@link Kind#IDROID}: the app's own kit, and the default, so the page looks like the
 *       settings it sits in.</li>
 *   <li>{@link Kind#ANDROID}: full-width rows on white, section headers in the primary colour,
 *       a filled button: what an Android settings screen looks like.</li>
 *   <li>{@link Kind#IOS}: grouped white cards on a grey canvas, a chevron on every row, a large
 *       title: what an iOS settings screen looks like.</li>
 * </ul>
 *
 * The choice is one preference, kept beside the panel's other ones, and it changes this page
 * only: every other screen keeps the look it has. {@code This changes this page only} is what
 * the page's own help says.
 */
final class PerformanceLook {
    private static final String KEY = "perf_look";

    enum Kind { IDROID, ANDROID, IOS }

    /** The colours and sizes of one surface, in dp and sp. */
    static final class Style {
        final Kind kind;
        int bg, card, line, textPrimary, textSecondary, accent, onAccent;
        float cardRadius, gap;
        int rowHeight, sideMargin, rowPadding;
        float titleSize, headingSize, rowTitleSize, rowDetailSize, monoSize, noteSize;
        boolean chevrons, upperHeaders, largeTitle, dividers;

        private Style(Kind kind) {
            this.kind = kind;
        }
    }

    private PerformanceLook() { }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE);
    }

    static Kind saved(Context c) {
        String v = prefs(c).getString(KEY, Kind.IDROID.name());
        for (Kind k : Kind.values()) if (k.name().equals(v)) return k;
        return Kind.IDROID;
    }

    static void save(Context c, Kind kind) {
        prefs(c).edit().putString(KEY, kind.name()).apply();
    }

    /** The style of one surface. The colours of the app's own look come from ThemePrefs. */
    static Style of(Context c, Kind kind) {
        Style s;
        switch (kind) {
            case ANDROID:
                s = new Style(kind);
                s.bg = 0xFFF7F5FA;
                s.card = 0xFFFFFFFF;
                s.line = 0xFFE3E1E9;
                s.textPrimary = 0xFF1C1B1F;
                s.textSecondary = 0xFF49454F;
                s.accent = 0xFF6750A4;
                s.onAccent = 0xFFFFFFFF;
                s.cardRadius = 12;
                s.gap = 0;
                s.rowHeight = 64;
                s.sideMargin = 0;
                s.rowPadding = 20;
                s.titleSize = 28;
                s.headingSize = 14;
                s.rowTitleSize = 16;
                s.rowDetailSize = 14;
                s.monoSize = 11.5f;
                s.noteSize = 12;
                s.dividers = true;
                s.largeTitle = true;
                return s;
            case IOS:
                s = new Style(kind);
                s.bg = 0xFFF2F2F7;
                s.card = 0xFFFFFFFF;
                s.line = 0xFFD9D9DE;
                s.textPrimary = 0xFF000000;
                s.textSecondary = 0xFF8A8A8E;
                s.accent = 0xFF007AFF;
                s.onAccent = 0xFFFFFFFF;
                s.cardRadius = 10;
                s.gap = 0;
                s.rowHeight = 48;
                s.sideMargin = 16;
                s.rowPadding = 16;
                s.titleSize = 34;
                s.headingSize = 13;
                s.rowTitleSize = 17;
                s.rowDetailSize = 13;
                s.monoSize = 11.5f;
                s.noteSize = 13;
                s.chevrons = true;
                s.upperHeaders = true;
                s.largeTitle = true;
                return s;
            default:
                s = new Style(Kind.IDROID);
                s.bg = ThemePrefs.bg(c);
                s.card = ThemePrefs.card(c);
                s.line = ThemePrefs.line(c);
                s.textPrimary = ThemePrefs.textPrimary(c);
                s.textSecondary = ThemePrefs.textSecondary(c);
                s.accent = ThemePrefs.accent(c);
                s.onAccent = ThemePrefs.onAccent(c);
                s.cardRadius = 16;
                s.gap = 2;
                s.rowHeight = 56;
                s.sideMargin = 16;
                s.rowPadding = 16;
                s.titleSize = 22;
                s.headingSize = 12.5f;
                s.rowTitleSize = 16;
                s.rowDetailSize = 12.5f;
                s.monoSize = 12;
                s.noteSize = 12;
                return s;
        }
    }
}
