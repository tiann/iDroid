// SPDX-License-Identifier: GPL-3.0-or-later

package android.os;

import java.util.ArrayDeque;

public class Handler {
    public static ArrayDeque<Runnable> pending;
    public Handler(Looper looper) {}
    public boolean post(Runnable r) {
        if (pending == null) r.run();
        else pending.add(r);
        return true;
    }
}
