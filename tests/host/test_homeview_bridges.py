# SPDX-License-Identifier: GPL-3.0-or-later
"""Verify HomeView stages idroid-daemon (DNS/location) and wires the Android location bridge."""

from pathlib import Path
import os
import subprocess
import tempfile
import unittest

from test_guest_files_cleanup import ANDROID_STUBS
from test_video_decoder_link import PANEL, write_stub

ROOT = Path(__file__).resolve().parents[2]

PANEL_STUBS = {
    "BundleAssets": """
        public static final java.util.List<String> INSTALLED = new java.util.ArrayList<>();
        public static boolean stageTvDaemon = true;
        public static java.io.File stampFile(java.io.File dir, String prefix, java.io.File to) { return null; }
        public interface ModeSetter { void set(java.io.File f, int mode) throws java.io.IOException; }
        public static int install(java.io.File apk, String prefix, java.io.File to, boolean a,
                                  ModeSetter m, java.io.File stamp) throws java.io.IOException {
            INSTALLED.add(prefix + "->" + to.getName());
            if ("assets/daemons-tv/".equals(prefix)) {
                if (!stageTvDaemon) return 0;
                to.mkdirs();
                java.nio.file.Files.write(new java.io.File(to, "idroid-daemon").toPath(), new byte[] {'u'});
            }
            return 1;
        }
    """,
    "CameraLink": """
        public static final String HAS_WIDE = "hasWide", ULTRA_WIDE = "ultraWide";
        public static org.json.JSONObject capabilities(android.content.Context c)
                throws android.hardware.camera2.CameraAccessException, org.json.JSONException { return null; }
    """,
    "CarPlay": """
        public static boolean enabled(android.content.Context c) { return false; }
        public static void stop() {}
    """,
    "Device": """
        PHONE, PHONE_18, PAD, MAC, WATCH, TV, HOMEVIEW, VISION;
        public static Device active = HOMEVIEW;
        public static Device current(android.content.Context c) { return active; }
        public boolean installed(android.content.Context c) { return false; }
        public boolean ios() { return this == PHONE || this == PHONE_18 || this == PAD; }
        public boolean iphone() { return this == PHONE || this == PHONE_18; }
        public boolean tvos() { return this == TV || this == HOMEVIEW; }
        public boolean locationBridge() { return ios() || this == MAC || this == HOMEVIEW; }
        public String appCryptex() { return null; }
        public String deviceTree() { return "dt"; }
    """,
    "FirmwareDownload": """
        public static java.io.File file(android.content.Context c, String member) { return new java.io.File(member); }
        public static java.io.File dir(android.content.Context c) { return new java.io.File("."); }
        public static FirmwareDownload forMember(Device d, int a, int b, long deadline) { return null; }
        public boolean isStopped() { return false; }
        public boolean isTimedOut() { return false; }
        public void fetchMemberResumable(String member, java.io.File dst) throws java.io.IOException {}
        public void run() {}
        public void stop() {}
    """,
    "FirmwareInstall": "public static boolean deleteTree(java.io.File f) { return true; }",
    "MicLink": """
        public static void prepare(android.content.Context c, java.io.File home) {}
        public static void prepare(android.content.Context c, Device d, java.io.File home) {}
        public static boolean available(android.content.Context c) { return false; }
    """,
    "Pin": """
        public static String[] wrap(String... args) { return args; }
        public static void wrap(java.util.List<String> args) {}
    """,
    "Setup": "public static long freeStorage(android.content.Context c) { return 0; }",
}

GUEST_FILES_DRIVER = """package dev.idroid.panel;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import java.io.File;
import java.nio.file.Files;

public class HomeViewStageProbe {
    static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    static File makeRoot(File base, String name) throws Exception {
        File root = new File(base, name + "/root");
        File bootCount = new File(root, "private/var/mobile/Library/Caches/com.apple.PreBoard/BootCount");
        bootCount.getParentFile().mkdirs();
        Files.write(bootCount.toPath(), new byte[] {'1'});
        File libexec = new File(root, "usr/libexec");
        libexec.mkdirs();
        Files.write(new File(libexec, "idroid-dns").toPath(), new byte[] {'d'});
        Files.write(new File(libexec, "idroid-installd").toPath(), new byte[] {'i'});
        return root;
    }

    static Context fakeContext(File home) {
        final ApplicationInfo info = new ApplicationInfo();
        info.nativeLibraryDir = new File(home, "no-lib").getPath();
        info.sourceDir = new File(home, "no-apk").getPath();
        return new Context() {
            @Override public ApplicationInfo getApplicationInfo() { return info; }
            @Override public File getFilesDir() { return home; }
        };
    }

    public static void main(String[] args) throws Exception {
        File tmp = Files.createTempDirectory("homeview-stage").toFile();

        // 1. HomeView stages assets/daemons-tv/ (idroid-daemon with DNS + location), removes
        //    retired idroid-dns/idroid-installd and PreBoard BootCount, and skips TV-only hooks.
        File hvRoot = makeRoot(tmp, "homeview");
        BundleAssets.INSTALLED.clear();
        BundleAssets.stageTvDaemon = true;
        Device.active = Device.HOMEVIEW;
        GuestFiles.install(fakeContext(hvRoot.getParentFile()), hvRoot, false, false, false, false);
        check(!new File(hvRoot, "private/var/mobile/Library/Caches/com.apple.PreBoard/BootCount").exists(),
                "HomeView must delete PreBoard BootCount");
        check(new File(hvRoot, "usr/libexec/idroid-daemon").isFile(),
                "HomeView must stage idroid-daemon");
        check(!new File(hvRoot, "usr/libexec/idroid-dns").exists(),
                "HomeView must delete retired idroid-dns after idroid-daemon stages");
        check(!new File(hvRoot, "usr/libexec/idroid-installd").exists(),
                "HomeView must delete retired idroid-installd after idroid-daemon stages");
        check(BundleAssets.INSTALLED.contains("assets/daemons-tv/->libexec"),
                "HomeView must stage assets/daemons-tv/ into usr/libexec: " + BundleAssets.INSTALLED);
        check(!BundleAssets.INSTALLED.contains("assets/hooks-tvos/->lib"),
                "HomeView must not stage TV-only hooks-tvos: " + BundleAssets.INSTALLED);

        // 1b. If replacement staging returns 0 (missing asset or extraction failure), HomeView
        //     must preserve an existing legacy idroid-dns binary rather than breaking DNS.
        File hvFallbackRoot = makeRoot(tmp, "homeview-fallback");
        BundleAssets.INSTALLED.clear();
        BundleAssets.stageTvDaemon = false;
        Device.active = Device.HOMEVIEW;
        GuestFiles.install(fakeContext(hvFallbackRoot.getParentFile()), hvFallbackRoot, false, false, false, false);
        check(!new File(hvFallbackRoot, "usr/libexec/idroid-daemon").exists(),
                "failed staging must not create idroid-daemon");
        check(new File(hvFallbackRoot, "usr/libexec/idroid-dns").isFile(),
                "HomeView must preserve legacy idroid-dns when replacement staging returns 0");
        check(new File(hvFallbackRoot, "usr/libexec/idroid-installd").isFile(),
                "HomeView must preserve legacy idroid-installd when replacement staging returns 0");
        BundleAssets.stageTvDaemon = true;

        // 2. Apple TV stages both assets/daemons-tv/ and assets/hooks-tvos/.
        File tvRoot = makeRoot(tmp, "tv");
        BundleAssets.INSTALLED.clear();
        Device.active = Device.TV;
        GuestFiles.install(fakeContext(tvRoot.getParentFile()), tvRoot, false, false, false, false);
        check(BundleAssets.INSTALLED.contains("assets/daemons-tv/->libexec"),
                "Apple TV must stage assets/daemons-tv/: " + BundleAssets.INSTALLED);
        check(BundleAssets.INSTALLED.contains("assets/hooks-tvos/->lib"),
                "Apple TV must stage assets/hooks-tvos/: " + BundleAssets.INSTALLED);

        // 3. Watch does not stage tvOS daemons.
        File watchRoot = makeRoot(tmp, "watch");
        BundleAssets.INSTALLED.clear();
        Device.active = Device.WATCH;
        GuestFiles.install(fakeContext(watchRoot.getParentFile()), watchRoot, false, false, false, false);
        check(BundleAssets.INSTALLED.isEmpty(),
                "Watch must not stage tvOS daemons: " + BundleAssets.INSTALLED);

        System.out.println("HomeViewStageProbe OK");
    }
}
"""

DEVICE_STUBS = {
    "android.annotation.TargetApi": "public @interface TargetApi { int value(); }",
    "android.app.Activity": "extends android.content.Context {}",
    "android.content.Context": """
        public static final int MODE_PRIVATE = 0;
        public java.io.File getFilesDir() { return new java.io.File("."); }
        public SharedPreferences getSharedPreferences(String name, int mode) { return null; }
        public <T> T getSystemService(Class<T> c) { return null; }
        public android.view.Display getDisplay() { return null; }
        public Context createDisplayContext(android.view.Display d) { return this; }
        public Context createWindowContext(int type, android.os.Bundle options) { return this; }
        public android.content.res.Resources getResources() { return null; }
    """,
    "android.content.SharedPreferences": """
        public interface Editor {
            Editor putString(String k, String v);
            void apply();
        }
        public boolean getBoolean(String k, boolean d) { return d; }
        public String getString(String k, String d) { return d; }
        public Editor edit() { return null; }
    """,
    "android.content.res.Resources": "public android.util.DisplayMetrics getDisplayMetrics() { return null; }",
    "android.graphics.Insets": "public int left, top, right, bottom;",
    "android.graphics.Path": "",
    "android.graphics.Point": "public int x, y;",
    "android.graphics.Rect": """
        public int width() { return 0; }
        public int height() { return 0; }
    """,
    "android.graphics.RectF": """
        public float left, top, right, bottom;
        public void set(Rect r) {}
    """,
    "android.graphics.Region": """
        public Region() {}
        public Region(int l, int t, int r, int b) {}
        public boolean setPath(Path p, Region clip) { return false; }
        public Rect getBounds() { return new Rect(); }
        public boolean isRect() { return false; }
    """,
    "android.hardware.display.DisplayManager": """
        public android.view.Display getDisplay(int id) { return null; }
    """,
    "android.os.Build": "public static final class VERSION { public static int SDK_INT = 35; }",
    "android.os.Bundle": "",
    "android.os.PowerManager": "public boolean isPowerSaveMode() { return false; }",
    "android.text.SpannableStringBuilder": """
        implements CharSequence {
        private final StringBuilder sb;
        public SpannableStringBuilder(CharSequence s) { sb = new StringBuilder(s); }
        public int length() { return sb.length(); }
        public char charAt(int i) { return sb.charAt(i); }
        public CharSequence subSequence(int s, int e) { return sb.subSequence(s, e); }
        public SpannableStringBuilder replace(int s, int e, CharSequence t) { sb.replace(s, e, t.toString()); return this; }
        public String toString() { return sb.toString(); }
    }""",
    "android.util.DisplayMetrics": "public int widthPixels, heightPixels, densityDpi;",
    "android.util.Log": "public static int w(String tag, String msg, Throwable t) { return 0; }",
    "android.view.Display": """
        public static final int DEFAULT_DISPLAY = 0;
        public static final class Mode {
            public int getPhysicalWidth() { return 0; }
            public int getPhysicalHeight() { return 0; }
        }
        public Mode getMode() { return null; }
        public DisplayCutout getCutout() { return null; }
        public void getRealSize(android.graphics.Point p) {}
        public void getRealMetrics(android.util.DisplayMetrics m) {}
        public int getRotation() { return 0; }
        public int getDisplayId() { return 0; }
    """,
    "android.view.DisplayCutout": """
        public java.util.List<android.graphics.Rect> getBoundingRects() { return java.util.Collections.emptyList(); }
        public android.graphics.Path getCutoutPath() { return null; }
    """,
    "android.view.WindowInsets": """
        public static final class Type { public static int navigationBars() { return 0; } }
        public android.graphics.Insets getInsetsIgnoringVisibility(int type) { return new android.graphics.Insets(); }
    """,
    "android.view.WindowManager": """
        public static final class LayoutParams { public static final int TYPE_APPLICATION = 2; }
        public WindowMetrics getMaximumWindowMetrics() { return null; }
    """,
    "android.view.WindowMetrics": """
        public android.graphics.Rect getBounds() { return new android.graphics.Rect(); }
        public WindowInsets getWindowInsets() { return new WindowInsets(); }
    """,
}

DEVICE_PANEL_STUBS = {
    "BootStats": "static int optionWidth(String opt) { return 1; }",
    "DeviceTier": "static boolean preferLightDisplay(long mem, int s, boolean f, boolean c) { return false; } static boolean isMidLowCpu() { return false; }",
    "DownloadService": "static boolean running() { return false; } static boolean cleaning() { return false; }",
    "ExternalDisplay": "static android.view.Display pickBootDisplay(android.content.Context c) { return null; }",
    "FirmwareDownload": "static java.io.File dir(android.content.Context c) { return new java.io.File(\".\"); } static boolean hasDownload(android.content.Context c) { return false; }",
    "FirmwareStaging": "static boolean exists(java.io.File home) { return false; }",
    "Gpu": "static boolean rememberedSmallFloor(android.content.Context c) { return false; } static int defaultDisplayShortSide(android.content.Context c) { return 0; }",
    "Kernel": "static java.io.File home(android.content.Context c) { return new java.io.File(\".\"); }",
    "MainActivity": "static final String STATUS_ROOM = \"status-room\", NAV_BAR = \"nav-bar\";",
    "MacDesktop": """
        static final int LOCAL_AUTO_CAP = 1920, LOCAL_NATIVE_CAP = 0;
        static int[] resolvePanelGeometry(MacDesktopPrefs p, boolean ext, int cap, int w, int h, int d, boolean port) {
            return new int[] {w, h, d};
        }
    """,
    "MacDesktopPrefs": "static MacDesktopPrefs load(android.content.Context c) { return new MacDesktopPrefs(); }",
    "R": "public static final class string { public static final int settings_mac_orientation_landscape = 1, settings_mac_orientation_portrait = 2; }",
    "Setup": "static long totalMemory(android.content.Context c) { return 0; } static boolean done(android.content.Context c) { return false; }",
    "WatchActivity": "static boolean companion = false;",
}

DEVICE_DRIVER = """package dev.idroid.panel;

public class DeviceLocationBridgeProbe {
    static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        check(Device.PHONE.locationBridge(), "PHONE must bridge location");
        check(Device.PHONE_18.locationBridge(), "PHONE_18 must bridge location");
        check(Device.PAD.locationBridge(), "PAD must bridge location");
        check(Device.MAC.locationBridge(), "MAC must bridge location");
        check(Device.HOMEVIEW.locationBridge(), "HOMEVIEW must bridge location");
        check(!Device.TV.locationBridge(), "TV must not bridge location");
        check(!Device.WATCH.locationBridge(), "WATCH must not bridge location");
        check(!Device.VISION.locationBridge(), "VISION must not bridge location");
        System.out.println("DeviceLocationBridgeProbe OK");
    }
}
"""

C_HOST_FIX_TEST = r"""
#include <assert.h>
#include <stdio.h>
#include "host-fix.h"

int main(void) {
  assert(host_location_tvos_machine("HomeAccessory17,1"));
  assert(host_location_tvos_machine("HomeAccessory17,2"));
  assert(!host_location_tvos_machine("AppleTV14,1"));
  assert(!host_location_tvos_machine("iPhone14,7"));
  assert(!host_location_tvos_machine(""));
  assert(!host_location_tvos_machine(NULL));
  puts("host_location_tvos_machine OK");
  return 0;
}
"""


class HomeViewBridgesTest(unittest.TestCase):
    def test_guest_files_stages_daemons_tv_for_homeview(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for name, body in ANDROID_STUBS.items():
                if body.lstrip().startswith("extends Exception"):
                    pkg, cls = name.rsplit(".", 1)
                    d = root / Path(*pkg.split("."))
                    d.mkdir(parents=True, exist_ok=True)
                    src = f"package {pkg}; public class {cls} {body.strip()}"
                    if not src.endswith("}"):
                        src += " {}"
                    (d / f"{cls}.java").write_text(src + "\n", encoding="utf-8")
                else:
                    write_stub(root, name, body)
            pkg_dir = root / "dev/idroid/panel"
            pkg_dir.mkdir(parents=True, exist_ok=True)
            for cls, body in PANEL_STUBS.items():
                kind = "enum" if cls == "Device" else "class"
                (pkg_dir / f"{cls}.java").write_text(
                    f"package dev.idroid.panel; public {kind} {cls} {{\n{body}\n}}\n",
                    encoding="utf-8",
                )
            (pkg_dir / "HomeViewStageProbe.java").write_text(GUEST_FILES_DRIVER, encoding="utf-8")
            subprocess.run(
                ["javac", "--release", "8", "-encoding", "UTF-8", "-d", tmp,
                 *root.rglob("*.java"), PANEL / "BootWait.java", PANEL / "GuestFiles.java"],
                check=True, timeout=30,
            )
            out = subprocess.check_output(
                ["java", "-cp", tmp, "dev.idroid.panel.HomeViewStageProbe"],
                text=True, timeout=20,
            )
            self.assertIn("HomeViewStageProbe OK", out)

    def test_device_location_bridge_matrix(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for name, body in DEVICE_STUBS.items():
                pkg, cls = name.rsplit(".", 1)
                d = root / Path(*pkg.split("."))
                d.mkdir(parents=True, exist_ok=True)
                if body.lstrip().startswith("public @interface"):
                    (d / f"{cls}.java").write_text(f"package {pkg}; {body}\n", encoding="utf-8")
                elif body.lstrip().startswith("extends ") or body.lstrip().startswith("implements "):
                    (d / f"{cls}.java").write_text(
                        f"package {pkg}; public class {cls} {body.strip()}\n", encoding="utf-8"
                    )
                else:
                    write_stub(root, name, body)
            pkg_dir = root / "dev/idroid/panel"
            pkg_dir.mkdir(parents=True, exist_ok=True)
            for cls, body in DEVICE_PANEL_STUBS.items():
                (pkg_dir / f"{cls}.java").write_text(
                    f"package dev.idroid.panel; class {cls} {{\n{body}\n}}\n",
                    encoding="utf-8",
                )
            (pkg_dir / "DeviceLocationBridgeProbe.java").write_text(DEVICE_DRIVER, encoding="utf-8")
            subprocess.run(
                ["javac", "--release", "8", "-encoding", "UTF-8", "-d", tmp,
                 *root.rglob("*.java"), PANEL / "PhoneDisplay.java", PANEL / "Device.java"],
                check=True, timeout=30,
            )
            out = subprocess.check_output(
                ["java", "-cp", tmp, "dev.idroid.panel.DeviceLocationBridgeProbe"],
                text=True, timeout=20,
            )
            self.assertIn("DeviceLocationBridgeProbe OK", out)

    def test_host_fix_tvos_machine_helper(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "test_tvos_machine.c"
            exe = Path(tmp) / "test_tvos_machine"
            src.write_text(C_HOST_FIX_TEST, encoding="utf-8")
            subprocess.run(
                [os.environ.get("CC", "cc"), "-std=c11", "-O1", "-Wall", "-Wextra", "-Werror",
                 "-I", str(ROOT / "guest/location"), str(src), "-o", str(exe)],
                check=True, timeout=30,
            )
            out = subprocess.check_output([str(exe)], text=True, timeout=10)
            self.assertIn("host_location_tvos_machine OK", out)


if __name__ == "__main__":
    unittest.main()
