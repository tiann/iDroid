// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.provider.CalendarContract;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * Android's calendar events, for iOS's Calendar: each event that is new or changed since the
 * last time goes as JSON to /private/var/idroid/calendar-in in the root, named by its Android
 * id; an event deleted on Android goes as {"deleted":true}. The calendar module of the host
 * bridges' daemon (guest/hostd/calendar.m) saves each to an "Android" calendar, in place of what
 * it made of it before, and removes what it made of a deleted one. Events that ended more than
 * kPastDays ago and are not recurring are left out. Runs as the app shows, with the calendar
 * permission (MainActivity asks for it), on a thread of its own.
 */
final class CalendarSync {
    private static final String TAG = "iDroid";
    private static final long kPastDays = 30;
    private static final int kMaxEvents = 2000;
    private static boolean running;

    private CalendarSync() { }

    static boolean permitted(Context c) {
        return c.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED;
    }

    static synchronized void start(Context context) {
        if (running || !permitted(context)) return;
        running = true;
        Context c = context.getApplicationContext();
        File home = Kernel.home(c);  // the device now: a switch meanwhile does not move the sync
        new Thread(() -> {
            try {
                sync(c, home);
            } catch (RuntimeException e) {
                Log.w(TAG, "calendar: sync failed", e);
            } finally {
                synchronized (CalendarSync.class) {
                    running = false;
                }
            }
        }, "calendar").start();
    }

    private static final String[] COLUMNS = {
        CalendarContract.Events._ID, CalendarContract.Events.TITLE, CalendarContract.Events.DTSTART,
        CalendarContract.Events.DTEND, CalendarContract.Events.DURATION, CalendarContract.Events.ALL_DAY,
        CalendarContract.Events.EVENT_LOCATION, CalendarContract.Events.DESCRIPTION, CalendarContract.Events.RRULE,
        CalendarContract.Events.EVENT_TIMEZONE,
    };

    private static void sync(Context c, File home) {
        SyncState state = new SyncState(home, "calendar");
        Map<String, String> sentBefore = new HashMap<>();  // id -> hash of what was sent
        for (String k : state.values.stringPropertyNames()) sentBefore.put(k, state.values.getProperty(k));
        File dir = new File(home, "root/private/var/idroid/calendar-in");
        long since = System.currentTimeMillis() - kPastDays * 86_400_000L;
        ContentResolver cr = c.getContentResolver();
        Map<String, String> now = new HashMap<>();
        Set<String> seen = new HashSet<>();
        int sent = 0;
        try (Cursor q = cr.query(CalendarContract.Events.CONTENT_URI, COLUMNS,
                CalendarContract.Events.DELETED + " = 0 AND (" + CalendarContract.Events.RRULE + " IS NOT NULL OR "
                        + CalendarContract.Events.DTEND + " >= ? OR " + CalendarContract.Events.DTSTART + " >= ?)",
                new String[] {Long.toString(since), Long.toString(since)}, CalendarContract.Events.DTSTART + " DESC")) {
            if (q == null) return;
            dir.mkdirs();
            while (q.moveToNext() && seen.size() < kMaxEvents) {
                String id = "e" + q.getLong(0);
                JSONObject e;
                try {
                    e = event(q);
                } catch (JSONException | RuntimeException x) {
                    continue;
                }
                if (e == null) continue;
                seen.add(id);
                String text = e.toString(), hash = Integer.toHexString(text.hashCode());
                if (hash.equals(sentBefore.get(id))) continue;
                if (write(dir, id, text)) {
                    now.put(id, hash);
                    sent++;
                }
            }
        }
        int deleted = 0;
        for (String id : sentBefore.keySet()) {
            if (seen.contains(id) || !id.startsWith("e")) continue;
            if (exists(cr, id)) {  // only aged out of the window: left as it is on iOS
                now.put(id, null);
                continue;
            }
            if (write(dir, id, "{\"deleted\":true}")) {
                now.put(id, null);
                deleted++;
            }
        }
        if (!now.isEmpty()) {
            for (Map.Entry<String, String> m : now.entrySet()) {
                if (m.getValue() == null) state.values.remove(m.getKey());
                else state.values.setProperty(m.getKey(), m.getValue());
            }
            state.save();
        }
        if (sent + deleted > 0) Log.i(TAG, "calendar: " + sent + " events and " + deleted + " deletions to iOS");
    }

    private static boolean exists(ContentResolver cr, String id) {
        try (Cursor q = cr.query(CalendarContract.Events.CONTENT_URI, new String[] {CalendarContract.Events._ID},
                CalendarContract.Events._ID + " = ? AND " + CalendarContract.Events.DELETED + " = 0",
                new String[] {id.substring(1)}, null)) {
            return q != null && q.moveToFirst();
        } catch (RuntimeException e) {
            return true;  // unsure: delete nothing
        }
    }

    private static JSONObject event(Cursor q) throws JSONException {
        if (q.isNull(2)) return null;
        long start = q.getLong(2);
        long end;
        if (!q.isNull(3)) end = q.getLong(3);
        else end = start + duration(q.getString(4));
        if (end < start) end = start;
        boolean allDay = q.getInt(5) != 0;
        JSONObject e = new JSONObject();
        e.put("title", q.getString(1) == null ? "" : q.getString(1));
        if (allDay) {
            // Android keeps an all-day event's days as UTC midnights; iOS wants local days.
            SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            day.setTimeZone(TimeZone.getTimeZone("UTC"));
            e.put("allDay", true);
            e.put("startDay", day.format(start));
            e.put("endDay", day.format(Math.max(start, end - 86_400_000L)));  // Android's end is exclusive
        } else {
            e.put("start", start);
            e.put("end", end);
            if (q.getString(9) != null) e.put("timeZone", q.getString(9));
        }
        if (q.getString(6) != null && !q.getString(6).isEmpty()) e.put("location", q.getString(6));
        if (q.getString(7) != null && !q.getString(7).isEmpty()) e.put("notes", q.getString(7));
        JSONObject rule = rrule(q.getString(8));
        if (rule != null) e.put("repeat", rule);
        return e;
    }

    /** RFC 5545 DURATION (P1D, PT1H30M, P2W, PT3600S) in ms; an hour if unreadable. */
    static long duration(String d) {
        if (d == null) return 3_600_000L;
        long total = 0, n = 0;
        boolean any = false;
        for (char ch : d.toUpperCase(Locale.US).toCharArray()) {
            if (ch >= '0' && ch <= '9') {
                n = n * 10 + (ch - '0');
                continue;
            }
            long unit;
            switch (ch) {
                case 'W': unit = 7 * 86_400_000L; break;
                case 'D': unit = 86_400_000L; break;
                case 'H': unit = 3_600_000L; break;
                case 'M': unit = 60_000L; break;
                case 'S': unit = 1_000L; break;
                default: unit = 0;
            }
            if (unit != 0) {
                total += n * unit;
                any = true;
            }
            n = 0;
        }
        return any ? total : 3_600_000L;
    }

    /**
     * The part of an RRULE that EventKit's rules can hold: FREQ, INTERVAL, COUNT, UNTIL and plain
     * BYDAY (no ordinal) as weekdays 1 (Sunday) to 7. Null for none or an unknown frequency.
     */
    static JSONObject rrule(String r) throws JSONException {
        if (r == null || r.isEmpty()) return null;
        JSONObject o = new JSONObject();
        for (String part : r.split(";")) {
            int eq = part.indexOf('=');
            if (eq < 0) continue;
            String k = part.substring(0, eq).trim().toUpperCase(Locale.US), v = part.substring(eq + 1).trim().toUpperCase(Locale.US);
            switch (k) {
                case "FREQ": {
                    int f = "DAILY".equals(v) ? 0 : "WEEKLY".equals(v) ? 1 : "MONTHLY".equals(v) ? 2 : "YEARLY".equals(v) ? 3 : -1;
                    if (f < 0) return null;
                    o.put("freq", f);
                    break;
                }
                case "INTERVAL":
                    try {
                        o.put("interval", Math.max(1, Integer.parseInt(v)));
                    } catch (NumberFormatException e) { /* 1 */ }
                    break;
                case "COUNT":
                    try {
                        o.put("count", Integer.parseInt(v));
                    } catch (NumberFormatException e) { /* forever */ }
                    break;
                case "UNTIL": {
                    long t = until(v);
                    if (t > 0) o.put("until", t);
                    break;
                }
                case "BYDAY": {
                    JSONArray days = new JSONArray();
                    for (String d : v.split(",")) {
                        int w = "SU MO TU WE TH FR SA".indexOf(d.trim());
                        if (d.trim().length() != 2 || w < 0 || w % 3 != 0) {
                            days = null;  // "1MO", "-1FR": positions EventKit would need set apart
                            break;
                        }
                        days.put(w / 3 + 1);
                    }
                    if (days != null && days.length() > 0) o.put("days", days);
                    break;
                }
                default:
                    break;
            }
        }
        return o.has("freq") ? o : null;
    }

    private static long until(String v) {
        String[] fmts = {"yyyyMMdd'T'HHmmss'Z'", "yyyyMMdd'T'HHmmss", "yyyyMMdd"};
        for (String f : fmts) {
            if (f.replace("'", "").length() != v.length()) continue;
            SimpleDateFormat p = new SimpleDateFormat(f, Locale.US);
            p.setTimeZone(TimeZone.getTimeZone("UTC"));
            try {
                return p.parse(v).getTime();
            } catch (java.text.ParseException | NullPointerException e) {
                return 0;
            }
        }
        return 0;
    }

    private static boolean write(File dir, String id, String text) {
        File part = new File(dir, id + ".json.part"), f = new File(dir, id + ".json");
        try (FileOutputStream out = new FileOutputStream(part)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            part.delete();
            return false;
        }
        return part.renameTo(f);
    }
}
