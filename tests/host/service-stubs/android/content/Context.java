// SPDX-License-Identifier: GPL-3.0-or-later

package android.content;

import java.util.HashMap;
import java.util.Map;

/** Stands in for Android's Context: strings, services, and starts it was asked for. */
public class Context {
    private static final Map<Class<?>, Object> SERVICES = new HashMap<>();
    public final java.util.List<Intent> started = new java.util.ArrayList<>();

    public static void put(Class<?> type, Object service) { SERVICES.put(type, service); }

    @SuppressWarnings("unchecked")
    public <T> T getSystemService(Class<T> type) { return (T) SERVICES.get(type); }

    public ComponentNameHolder startService(Intent intent) { started.add(intent); return new ComponentNameHolder(); }

    public String getString(int id, Object... args) { return "s" + id + java.util.Arrays.toString(args); }

    public Context getApplicationContext() { return this; }

    public static final class ComponentNameHolder {}
}
