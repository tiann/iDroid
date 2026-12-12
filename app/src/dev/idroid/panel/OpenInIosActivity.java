// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Patterns;
import android.widget.Toast;

import java.util.regex.Matcher;

/**
 * "Open in iOS": a web link Android opens with iDroid (as a browser), or the first link in
 * text shared to it, goes to the openurl module of the host bridges' daemon
 * (guest/hostd/openurl.m), which opens it in iOS (Safari for the web); iOS comes to the screen.
 */
public final class OpenInIosActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String url = url(getIntent());
        if (url == null) {
            finish();
            return;
        }
        if (Setup.needed(this) || !Device.current(this).ios()) {
            Toast.makeText(this, R.string.openurl_unavailable, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        new HostBridge(this).write("openurl", "1 " + System.currentTimeMillis() + " " + url + "\n");
        startActivity(new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        finish();
    }

    /** The link to open, with nothing in it that would split the module's line; null if none. */
    private static String url(Intent i) {
        String u = null;
        if (Intent.ACTION_VIEW.equals(i.getAction()) && i.getData() != null) {
            u = i.getData().toString();
        } else if (Intent.ACTION_SEND.equals(i.getAction())) {
            CharSequence text = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (text != null) {
                Matcher m = Patterns.WEB_URL.matcher(text);
                if (m.find()) u = m.group();
            }
        }
        if (u == null) return null;
        Uri parsed = Uri.parse(u.trim());
        if (parsed.getScheme() == null) parsed = Uri.parse("https://" + u.trim());
        String s = parsed.getScheme().toLowerCase(java.util.Locale.ROOT);
        if (!s.equals("http") && !s.equals("https")) return null;
        String out = parsed.toString().replace(" ", "%20").replace("\t", "%09").replace("\n", "").replace("\r", "");
        // The whole line ("1 SEQ URL\n") must fit the guest's limit, or the link is not offered.
        return out.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > HostBridge.RECORD_MAX - 64 ? null : out;
    }
}
