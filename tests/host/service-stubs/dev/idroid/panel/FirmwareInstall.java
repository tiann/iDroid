// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.net.Uri;

class FirmwareInstall {
    static final Status status = new Status();

    FirmwareInstall(Context c) {}

    FirmwareInstall(Context c, Uri uri) {}

    static long total() { return 100; }

    static String stepText(Context c, int step) { return "step"; }

    static String progressDetail(Context c) { return "detail"; }

    void run() {}

    void stop() {}

    static final class Status {
        double done;
        int step;
    }
}
