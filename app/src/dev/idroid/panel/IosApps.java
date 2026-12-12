// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * iOS's apps, on Android's home screen: the apps module of the host bridges' daemon
 * (guest/hostd/apps.m) lists the apps iOS's Home Screen shows, with their icons; this activity
 * lists them (from a launcher shortcut "iOS apps", or iDroid's long-press menu), opens one with
 * a tap and pins it to Android's home screen with a long press. A pinned shortcut (Launch)
 * hands the app's bundle ID to the module, which opens it as iOS comes to the screen (booting
 * it first if it is not running). The last three opened are also in iDroid's long-press menu.
 * Only for the phone and iPad systems, which carry the daemon.
 */
public final class IosApps extends Activity {
    private static final String TAG = "iDroid";
    static final String EXTRA_BUNDLE = "dev.idroid.panel.BUNDLE";
    private static final Pattern BUNDLE = Pattern.compile("[A-Za-z0-9.\\-]{1,200}");
    private static final int RECENT = 3;

    static final class App {
        final String bundle, name;

        App(String bundle, String name) {
            this.bundle = bundle;
            this.name = name;
        }
    }

    private static File dir(Context c) {
        return new File(Kernel.home(c), "root/private/var/idroid");
    }

    /** Whether the system chosen has no host bridges (a watch's or a Mac's). */
    static boolean off(Context c) {
        return !Device.current(c).ios();
    }

    static List<App> list(Context c) {
        List<App> apps = new ArrayList<>();
        String text;
        try {
            text = new String(Files.readAllBytes(new File(dir(c), "apps").toPath()), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            return apps;
        }
        for (String line : text.split("\n")) {
            String[] f = line.split("\t", -1);
            if (f.length >= 3 && f[0].equals("1") && BUNDLE.matcher(f[1]).matches()) apps.add(new App(f[1], f[2]));
        }
        return apps;
    }

    static Bitmap icon(Context c, String bundle) {
        File f = new File(dir(c), "app-icons/" + bundle + ".png");
        return f.isFile() ? BitmapFactory.decodeFile(f.getPath()) : null;
    }

    private static Intent launchIntent(Context c, String bundle) {
        return new Intent(c, Launch.class).setAction(Intent.ACTION_VIEW).putExtra(EXTRA_BUNDLE, bundle)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    private static ShortcutInfo shortcut(Context c, App app, int rank) {
        Bitmap b = icon(c, app.bundle);
        ShortcutInfo.Builder s = new ShortcutInfo.Builder(c, "ios:" + app.bundle)
                .setShortLabel(app.name.isEmpty() ? app.bundle : app.name)
                .setIntent(launchIntent(c, app.bundle))
                .setRank(rank);
        if (b != null) s.setIcon(Icon.createWithAdaptiveBitmap(padded(b)));
        else s.setIcon(Icon.createWithResource(c, R.mipmap.ic_launcher));
        return s.build();
    }

    /** An adaptive icon's bitmap: iOS's square icon in the middle 2/3, the rest its edge colour. */
    private static Bitmap padded(Bitmap b) {
        int size = Math.max(b.getWidth(), b.getHeight()) * 3 / 2;
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas canvas = new android.graphics.Canvas(out);
        canvas.drawColor(b.getPixel(b.getWidth() / 2, 1) | 0xff000000);
        float l = (size - b.getWidth()) / 2f, t = (size - b.getHeight()) / 2f;
        canvas.drawBitmap(b, l, t, null);
        return out;
    }

    /** iDroid's long-press menu: "iOS apps", then the apps opened last. */
    static void publish(Context c) {
        ShortcutManager sm = c.getSystemService(ShortcutManager.class);
        if (sm == null) return;
        if (off(c)) {
            sm.removeAllDynamicShortcuts();
            return;
        }
        List<ShortcutInfo> list = new ArrayList<>();
        list.add(new ShortcutInfo.Builder(c, "ios-apps")
                .setShortLabel(c.getString(R.string.ios_apps))
                .setIcon(Icon.createWithResource(c, R.mipmap.ic_launcher))
                .setIntent(new Intent(c, IosApps.class).setAction(Intent.ACTION_VIEW))
                .setRank(0)
                .build());
        List<App> all = list(c);
        String[] recent = recent(c);
        int rank = 1;
        for (String bundle : recent) {
            for (App a : all) {
                if (a.bundle.equals(bundle)) list.add(shortcut(c, a, rank++));
            }
        }
        // The manifest's shortcuts (res/xml/shortcuts.xml) count against the same limit.
        int max = Math.max(1, sm.getMaxShortcutCountPerActivity() - sm.getManifestShortcuts().size());
        try {
            sm.setDynamicShortcuts(list.subList(0, Math.min(max, list.size())));
        } catch (RuntimeException e) {  // rate limits, a launcher that will not
            Log.w(TAG, "apps: cannot set shortcuts", e);
        }
    }

    private static String[] recent(Context c) {
        String s = c.getSharedPreferences("ios-apps", MODE_PRIVATE).getString("recent", "");
        return s.isEmpty() ? new String[0] : s.split(" ");
    }

    private static void opened(Context c, String bundle) {
        StringBuilder b = new StringBuilder(bundle);
        int n = 1;
        for (String r : recent(c)) {
            if (r.equals(bundle) || n == RECENT) continue;
            b.append(' ').append(r);
            n++;
        }
        SharedPreferences.Editor e = c.getSharedPreferences("ios-apps", MODE_PRIVATE).edit();
        e.putString("recent", b.toString()).apply();
    }

    /** Opens `bundle` in iOS: through the module, iOS brought to the screen (booted if need be). */
    static void open(Context c, String bundle) {
        if (bundle == null || !BUNDLE.matcher(bundle).matches()) return;
        new HostBridge(c).write("apps-launch", "1 " + System.currentTimeMillis() + " " + bundle + "\n");
        opened(c, bundle);
        c.startActivity(new Intent(c, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        ShortcutManager sm = c.getSystemService(ShortcutManager.class);
        if (sm != null) sm.reportShortcutUsed("ios:" + bundle);
    }

    /** A pinned or long-press shortcut's target. */
    public static final class Launch extends Activity {
        @Override
        protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            if (Setup.needed(this) || off(this)) {
                Toast.makeText(this, R.string.ios_apps_unavailable, Toast.LENGTH_LONG).show();
            } else {
                open(this, getIntent().getStringExtra(EXTRA_BUNDLE));
            }
            finish();
        }
    }

    private List<App> apps;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.ios_apps);
        if (Setup.needed(this) || off(this)) {
            Toast.makeText(this, R.string.ios_apps_unavailable, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        apps = list(this);
        ListView view = new ListView(this);
        if (apps.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.ios_apps_empty);
            int pad = (int) (24 * getResources().getDisplayMetrics().density);
            empty.setPadding(pad, pad, pad, pad);
            setContentView(empty);
            return;
        }
        view.setAdapter(new BaseAdapter() {
            @Override
            public int getCount() {
                return apps.size();
            }

            @Override
            public Object getItem(int i) {
                return apps.get(i);
            }

            @Override
            public long getItemId(int i) {
                return i;
            }

            @Override
            public View getView(int i, View old, ViewGroup parent) {
                float dp = getResources().getDisplayMetrics().density;
                LinearLayout row = old instanceof LinearLayout ? (LinearLayout) old : null;
                if (row == null) {
                    row = new LinearLayout(IosApps.this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                    row.setPadding((int) (16 * dp), (int) (8 * dp), (int) (16 * dp), (int) (8 * dp));
                    ImageView image = new ImageView(IosApps.this);
                    row.addView(image, new LinearLayout.LayoutParams((int) (44 * dp), (int) (44 * dp)));
                    TextView text = new TextView(IosApps.this);
                    text.setTextSize(17);
                    text.setPadding((int) (16 * dp), 0, 0, 0);
                    row.addView(text);
                }
                App a = apps.get(i);
                Bitmap b = icon(IosApps.this, a.bundle);
                ImageView image = (ImageView) row.getChildAt(0);
                if (b != null) image.setImageBitmap(b);
                else image.setImageResource(R.mipmap.ic_launcher);
                ((TextView) row.getChildAt(1)).setText(a.name);
                return row;
            }
        });
        view.setOnItemClickListener((parent, v, i, id) -> {
            open(this, apps.get(i).bundle);
            finish();
        });
        view.setOnItemLongClickListener((parent, v, i, id) -> {
            pin(apps.get(i));
            return true;
        });
        setContentView(view);
        Toast.makeText(this, R.string.ios_apps_hint, Toast.LENGTH_SHORT).show();
    }

    private void pin(App a) {
        ShortcutManager sm = getSystemService(ShortcutManager.class);
        if (sm == null || !sm.isRequestPinShortcutSupported()) {
            Toast.makeText(this, R.string.ios_apps_no_pin, Toast.LENGTH_LONG).show();
            return;
        }
        sm.requestPinShortcut(shortcut(this, a, 0), null);
    }
}
