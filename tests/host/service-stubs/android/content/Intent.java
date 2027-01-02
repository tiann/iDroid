// SPDX-License-Identifier: GPL-3.0-or-later

package android.content;

import java.util.HashMap;
import java.util.Map;

public class Intent {
    public static final int FLAG_GRANT_READ_URI_PERMISSION = 1;
    public static final int FLAG_ACTIVITY_CLEAR_TOP = 2;
    public static final int FLAG_ACTIVITY_SINGLE_TOP = 4;

    private String action;
    private android.net.Uri data;
    private final Map<String, Object> extras = new HashMap<>();

    public Intent() {}

    public Intent(Context context, Class<?> target) {}

    public String getAction() { return action; }
    public Intent setAction(String action) { this.action = action; return this; }
    public android.net.Uri getData() { return data; }
    public Intent setData(android.net.Uri data) { this.data = data; return this; }
    public Intent addFlags(int flags) { return this; }
    public Intent putExtra(String key, boolean value) { extras.put(key, value); return this; }
    public Intent putExtra(String key, String value) { extras.put(key, value); return this; }
    public boolean getBooleanExtra(String key, boolean fallback) {
        Object v = extras.get(key);
        return v instanceof Boolean ? (Boolean) v : fallback;
    }
    public String getStringExtra(String key) {
        Object v = extras.get(key);
        return v instanceof String ? (String) v : null;
    }
}
