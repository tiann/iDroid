// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * The files iOS has, from Android: one folder at a time, both directions of a copy, and the
 * actions a file manager has (open, copy across, delete).
 *
 * It opens at the guest's root, the whole of iOS: every file the firmware has, at the path
 * iOS itself uses, so that a path seen in either system names the same file in the other.
 * Starting inside one folder of the firmware ("My iPhone", /private/var/mobile/Media) showed
 * that folder's files and nothing else, and the two sides' trees looked unrelated. The
 * shared folder is one entry of the menu, not the top of the screen.
 *
 * There is no protocol between the two sides: iOS's root is this app's files/root, so a copy
 * is a write to it (IosFiles).
 */
public final class TransferActivity extends Activity {
    private static final int PICK = 0x4653;

    /** The guest's root: the top of the firmware, and of what the two systems share. */
    private static final String HOME = "/";

    /**
     * "My iPhone" is not a fixed path: it is `File Provider Storage` in the app group
     * `group.com.apple.FileProvider.LocalStorage`, whose container has a UUID the container
     * manager made (IosFiles.filesApp reads it back). The menu asks for it each time.
     */

    private static final int WHITE = 0xFFF5F5F7, GREY = 0xFF8E8E93, GREEN = 0xFF3DDC84;
    private static final int CARD = 0xFF1C1C1E, BG = 0xFF000000;

    private File dir;
    private boolean hidden;
    private final List<File> shown = new ArrayList<>();

    private TextView title, crumb, empty;
    private BaseAdapter adapter;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) hidden = saved.getBoolean("hidden", false);
        dir = location(HOME);
        if (dir == null) dir = IosFiles.root(this);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(BG);
        page.setFitsSystemWindows(true);

        page.addView(bar());

        ListView list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setBackgroundColor(BG);
        list.setPadding(dp(16), 0, dp(16), dp(8));
        list.setClipToPadding(false);
        adapter = new Adapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> open(shown.get(position)));
        page.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        empty = new TextView(this);
        empty.setText(R.string.transfer_empty);
        empty.setTextSize(15);
        empty.setTextColor(GREY);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(0, dp(48), 0, 0);
        empty.setVisibility(View.GONE);
        page.addView(empty);

        page.addView(actions());
        setContentView(page);
        reload();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("hidden", hidden);
    }

    // ---- the frame -------------------------------------------------------------------

    /** The title bar: back, the folder's name, and the path it is at under it. */
    private View bar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(10), dp(8), dp(6));

        TextView back = new TextView(this);
        back.setText("\u2039");
        back.setTextSize(32);
        back.setTextColor(GREEN);
        back.setGravity(Gravity.CENTER);
        back.setPadding(dp(10), 0, dp(8), dp(2));
        back.setBackground(ripple(10));
        back.setOnClickListener(v -> up());
        bar.addView(back);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        title = new TextView(this);
        title.setTextSize(22);
        title.setTextColor(WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        crumb = new TextView(this);
        crumb.setTextSize(12);
        crumb.setTextColor(GREY);
        crumb.setSingleLine();
        crumb.setEllipsize(TextUtils.TruncateAt.START);
        texts.addView(title);
        texts.addView(crumb);
        bar.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView more = new TextView(this);
        more.setText("\u22ef");
        more.setTextSize(24);
        more.setTextColor(WHITE);
        more.setGravity(Gravity.CENTER);
        more.setPadding(dp(12), 0, dp(12), dp(6));
        more.setBackground(ripple(20));
        more.setOnClickListener(v -> menu());
        bar.addView(more);
        return bar;
    }

    /** The two copies: Android's files in, this folder's files out. */
    private View actions() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(16), dp(8), dp(16), dp(16));
        row.addView(button(R.string.transfer_send, true, v -> pick()), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        right.leftMargin = dp(10);
        row.addView(button(R.string.transfer_receive, false, v -> receiveAll()), right);
        return row;
    }

    private TextView button(int text, boolean primary, View.OnClickListener click) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextSize(15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(primary ? Color.BLACK : WHITE);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(12), dp(13), dp(12), dp(13));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(primary ? GREEN : CARD);
        b.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(0x33FFFFFF), bg, null));
        b.setOnClickListener(click);
        return b;
    }

    // ---- the list --------------------------------------------------------------------

    private final class Adapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int i) { return shown.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override
        public View getView(int i, View reuse, ViewGroup parent) {
            Row row = reuse != null && reuse.getTag() instanceof Row ? (Row) reuse.getTag() : new Row();
            File f = shown.get(i);
            boolean isDir = f.isDirectory();
            row.icon.setFolder(isDir);
            row.name.setText(f.getName());
            row.detail.setText(isDir ? getString(R.string.transfer_folder) : size(f));
            row.more.setOnClickListener(v -> actions(f));
            row.item.setOnClickListener(v -> open(f));
            row.item.setOnLongClickListener(v -> {
                actions(f);
                return true;
            });
            return row.item;
        }
    }

    /** One line: an icon, the name over a detail line, and the entry's own menu. */
    private final class Row {
        final LinearLayout item = new LinearLayout(TransferActivity.this);
        final Icon icon = new Icon();
        final TextView name = new TextView(TransferActivity.this);
        final TextView detail = new TextView(TransferActivity.this);
        final TextView more = new TextView(TransferActivity.this);

        Row() {
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(4), 0, dp(4), 0);
            item.setMinimumHeight(dp(62));
            item.setBackground(ripple(12));
            item.setTag(this);

            FrameLayout box = new FrameLayout(TransferActivity.this);
            box.setBackground(icon);
            item.addView(box, new LinearLayout.LayoutParams(dp(40), dp(40)));

            LinearLayout texts = new LinearLayout(TransferActivity.this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setPadding(dp(14), 0, dp(8), 0);
            name.setTextSize(17);
            name.setTextColor(WHITE);
            name.setSingleLine();
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            detail.setTextSize(13);
            detail.setTextColor(GREY);
            texts.addView(name);
            texts.addView(detail);
            item.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            more.setText("\u22ef");
            more.setTextSize(20);
            more.setTextColor(GREY);
            more.setGravity(Gravity.CENTER);
            more.setPadding(dp(10), dp(10), dp(10), dp(10));
            item.addView(more, new LinearLayout.LayoutParams(dp(44), dp(44)));
        }
    }

    /** A folder or a document, drawn: 40 dp, rounded, tinted. */
    private final class Icon extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private boolean folder = true;

        void setFolder(boolean f) {
            if (f != folder) {
                folder = f;
                invalidateSelf();
            }
        }

        @Override public void draw(Canvas canvas) {
            float w = getBounds().width(), h = getBounds().height();
            paint.setColor(folder ? 0xFF1F3D2B : 0xFF2C2C2E);
            rect.set(0, 0, w, h);
            canvas.drawRoundRect(rect, w * 0.26f, w * 0.26f, paint);
            paint.setColor(folder ? GREEN : GREY);
            if (folder) {
                // The tab of a folder, then the folder itself.
                rect.set(w * 0.18f, h * 0.28f, w * 0.50f, h * 0.40f);
                canvas.drawRoundRect(rect, h * 0.05f, h * 0.05f, paint);
                rect.set(w * 0.18f, h * 0.34f, w * 0.82f, h * 0.72f);
                canvas.drawRoundRect(rect, h * 0.08f, h * 0.08f, paint);
            } else {
                rect.set(w * 0.28f, h * 0.20f, w * 0.72f, h * 0.80f);
                canvas.drawRoundRect(rect, h * 0.06f, h * 0.06f, paint);
                paint.setColor(0xFF2C2C2E);
                rect.set(w * 0.36f, h * 0.34f, w * 0.64f, h * 0.38f);
                canvas.drawRect(rect, paint);
                rect.set(w * 0.36f, h * 0.46f, w * 0.64f, h * 0.50f);
                canvas.drawRect(rect, paint);
                rect.set(w * 0.36f, h * 0.58f, w * 0.56f, h * 0.62f);
                canvas.drawRect(rect, paint);
            }
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter cf) { paint.setColorFilter(cf); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    private Drawable ripple(float radius) {
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(radius));
        mask.setColor(Color.WHITE);
        return new RippleDrawable(android.content.res.ColorStateList.valueOf(0x33FFFFFF), null, mask);
    }

    // ---- navigation ------------------------------------------------------------------

    private File location(String guest) {
        File f = IosFiles.resolve(this, guest);
        return f != null && f.isDirectory() ? f : null;
    }

    private void up() {
        if (atHome()) {
            finish();
            return;
        }
        File parent = dir.getParentFile();
        String guest = parent == null ? null : IosFiles.guestPath(this, parent);
        if (guest != null) {
            dir = parent;
            reload();
        } else {
            dir = location(HOME);
            reload();
        }
    }

    private boolean atHome() {
        String guest = IosFiles.guestPath(this, dir);
        return guest != null && guest.equals(HOME);
    }

    private void open(File f) {
        if (f.isDirectory()) {
            dir = f;
            reload();
        } else {
            actions(f);
        }
    }

    private void reload() {
        shown.clear();
        File[] files = dir.listFiles();
        if (files != null) {
            Arrays.sort(files, (a, b) -> {
                if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                return a.getName().compareToIgnoreCase(b.getName());
            });
            for (File f : files) {
                if (!hidden && f.getName().startsWith(".")) continue;
                if (f.getName().endsWith(".part")) continue;  // a copy still arriving
                shown.add(f);
            }
        }
        title.setText(title());
        crumb.setText(crumb());
        adapter.notifyDataSetChanged();
        empty.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
    }

    /** "My iPhone" at the shared folder, else the folder's own name. */
    private String title() {
        if (atHome()) return getString(R.string.transfer_root_title);
        String name = dir.getName();
        return name.isEmpty() ? "/" : name;
    }

    /** The path with the shared folder written as its name, as Files shows it. */
    private String crumb() {
        String guest = IosFiles.guestPath(this, dir);
        if (guest == null) return "/";
        if (guest.equals(HOME)) return getString(R.string.transfer_root_summary);
        if (guest.startsWith(HOME + "/")) {
            return getString(R.string.transfer_root_title) + " / "
                    + guest.substring(HOME.length() + 1).replace("/", " / ");
        }
        return guest;
    }

    private void menu() {
        final List<String> items = new ArrayList<>();
        items.add(getString(R.string.transfer_home));
        items.add(getString(R.string.transfer_media));
        items.add(hidden ? getString(R.string.transfer_hide_hidden) : getString(R.string.transfer_show_hidden));
        items.add(getString(R.string.transfer_receive));
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setItems(items.toArray(new String[0]), (d, which) -> {
                    if (which == 0) {
                        dir = location(HOME);
                        reload();
                    } else if (which == 1) {
                        File filesApp = IosFiles.filesApp(this);
                        if (filesApp != null && filesApp.isDirectory()) {
                            dir = filesApp;
                            reload();
                        } else {
                            toast(getString(R.string.transfer_no_files_app));
                        }
                    } else if (which == 2) {
                        hidden = !hidden;
                        reload();
                    } else {
                        receiveAll();
                    }
                }).show();
    }

    /** What can be done with one entry: open it, copy it either way, or delete it. */
    private void actions(final File f) {
        final List<String> items = new ArrayList<>();
        if (f.isDirectory()) items.add(getString(R.string.transfer_open));
        items.add(getString(R.string.transfer_copy_android));
        items.add(getString(R.string.transfer_delete));
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(f.getName())
                .setItems(items.toArray(new String[0]), (d, which) -> {
                    String picked = items.get(which);
                    if (picked.equals(getString(R.string.transfer_open))) open(f);
                    else if (picked.equals(getString(R.string.transfer_copy_android))) copyOne(f);
                    else confirmDelete(f);
                }).show();
    }

    private void confirmDelete(final File f) {
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setMessage(getString(R.string.transfer_delete_confirm, f.getName()))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.transfer_delete, (d, w) -> delete(f))
                .show();
    }

    // ---- Android to iOS --------------------------------------------------------------

    private void pick() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(i, PICK);
        } catch (RuntimeException e) {
            toast(getString(R.string.transfer_no_picker));
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK || result != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int k = 0; k < data.getClipData().getItemCount(); ++k) uris.add(data.getClipData().getItemAt(k).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        final File target = dir;
        new Thread(() -> {
            int done = 0;
            String failed = null;
            for (Uri u : uris) {
                try {
                    IosFiles.put(TransferActivity.this, u, target);
                    ++done;
                } catch (IOException | RuntimeException e) {
                    failed = String.valueOf(e.getMessage());
                }
            }
            final int n = done;
            final String why = failed;
            runOnUiThread(() -> {
                if (why != null) toast(getString(R.string.transfer_failed, why));
                else toast(getString(R.string.transfer_sent, n));
                reload();
            });
        }).start();
    }

    // ---- iOS to Android --------------------------------------------------------------

    private void copyOne(final File f) {
        new Thread(() -> {
            try {
                final int n = pull(f);
                runOnUiThread(() -> {
                    toast(getString(R.string.transfer_received, n));
                    reload();
                });
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> toast(getString(R.string.transfer_failed, String.valueOf(e.getMessage()))));
            }
        }).start();
    }

    /** Every file of the folder shown, a folder's own files included. */
    private void receiveAll() {
        final File from = dir;
        new Thread(() -> {
            int n = 0;
            String why = null;
            try {
                n = pull(from);
            } catch (IOException | RuntimeException e) {
                why = String.valueOf(e.getMessage());
            }
            final int got = n;
            final String failed = why;
            runOnUiThread(() -> {
                if (failed != null) toast(getString(R.string.transfer_failed, failed));
                else if (got == 0) toast(getString(R.string.transfer_nothing_new));
                else toast(getString(R.string.transfer_received, got));
            });
        }).start();
    }

    /** Copies a file or a folder into Android's Downloads/iDroid, returning how many. */
    private int pull(File f) throws IOException {
        if (f.isDirectory()) {
            int n = 0;
            File[] files = f.listFiles();
            if (files == null) return 0;
            for (File c : files) {
                if (c.getName().startsWith(".")) continue;
                n += pull(c);
            }
            return n;
        }
        IosFiles.pull(this, f);
        return 1;
    }

    private void delete(final File f) {
        new Thread(() -> {
            final boolean ok = deleteTree(f);
            runOnUiThread(() -> {
                if (!ok) toast(getString(R.string.transfer_delete_failed, f.getName()));
                reload();
            });
        }).start();
    }

    private static boolean deleteTree(File f) {
        File[] files = f.isDirectory() ? f.listFiles() : null;
        if (files != null) for (File c : files) if (!deleteTree(c)) return false;
        return f.delete();
    }

    // ---- odds and ends ---------------------------------------------------------------

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }

    private static String size(File f) {
        long n = f.length();
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", n / 1024.0);
        if (n < 1024L * 1024 * 1024) return String.format(Locale.ROOT, "%.1f MB", n / 1048576.0);
        return String.format(Locale.ROOT, "%.1f GB", n / 1073741824.0);
    }
}
