// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

enum Device {
    PHONE;

    final String model = "iPhone14,7";

    static Device current(android.content.Context c) { return PHONE; }

    java.io.File home(android.content.Context c) { return new java.io.File(System.getProperty("java.io.tmpdir"), "idroid-download-service-test"); }

    String key() { return model; }

    String words(String text) { return text; }
}
