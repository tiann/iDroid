# SPDX-License-Identifier: GPL-3.0-or-later
"""A deletion whose App cryptex backfill never stopped must not report the system deleted."""

from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
PANEL = ROOT / "app/src/dev/idroid/panel"


def block(source, signature):
    start = source.index(signature)
    end = source.index("{", start) + 1
    depth = 1
    while depth:
        depth += (source[end] == "{") - (source[end] == "}")
        end += 1
    return source[start:end]


STUBS = {
    "android/content/Context.java": """package android.content;
        public class Context {
            public static final int MODE_PRIVATE = 0;
            public static java.io.File files;
            public java.io.File getFilesDir() { return files; }
            public SharedPreferences getSharedPreferences(String n, int m) { return new SharedPreferences(); }
        }""",
    "android/content/SharedPreferences.java": """package android.content;
        public class SharedPreferences {
            public Editor edit() { return new Editor(); }
            public static class Editor {
                public Editor remove(String k) { return this; }
                public Editor putBoolean(String k, boolean v) { return this; }
                public void apply() {}
            }
        }""",
    "dev/idroid/panel/Device.java": """package dev.idroid.panel;
        public class Device {
            public static final Device PHONE = new Device("iPhone"), WATCH = new Device("Watch"), MAC = new Device("Mac");
            public final String model;
            public Device(String model) { this.model = model; }
            public static Device current(android.content.Context c) { return WATCH; }
            public java.io.File home(android.content.Context c) {
                return new java.io.File(android.content.Context.files, model);
            }
            // Kernel.deleteLocked names the trash entry with the device key.
            public String key() { return model; }
        }""",
    "dev/idroid/panel/GuestFiles.java": """package dev.idroid.panel;
        public class GuestFiles {
            public static boolean backfillStops;
            public static boolean cancelAppCryptexBackfill(java.io.File root) { return backfillStops; }
        }""",
    "dev/idroid/panel/AndroidFolder.java": """package dev.idroid.panel;
        public class AndroidFolder { public static void stop(Device d) {} }""",
    "dev/idroid/panel/WifiLink.java": """package dev.idroid.panel;
        public class WifiLink { public static void stop() {} }""",
    "dev/idroid/panel/WatchActivity.java": """package dev.idroid.panel;
        public class WatchActivity {
            public static final String AUTO_FLOAT = "auto_float";
            public static void retire(android.content.Context c) {}
        }""",
    "dev/idroid/panel/NativeAlarms.java": """package dev.idroid.panel;
        public class NativeAlarms { public static final String ENABLED = "native_alarms"; }""",
    "dev/idroid/panel/IosFiles.java": """package dev.idroid.panel;
        public class IosFiles { public static void rootsChanged(android.content.Context c) {} }""",
    "dev/idroid/panel/SendActivity.java": """package dev.idroid.panel;
        public class SendActivity { public static final String PARTS = "parts"; }""",
    "dev/idroid/panel/Log.java": """package dev.idroid.panel;
        public class Log { public static void w(String tag, String message) {} }""",
}

KERNEL_PARTS = (
    "static File trash(",
    "private static boolean deleteLocked(",
)

WRAPPER = ("\n    static final String TAG = \"iDroidKernel\";\n"
           "    static void switchLocked(android.content.Context c, Device d) {}\n"
           "    static void killAll(boolean a, boolean b) {}\n"
           "    static boolean deleteForTest(android.content.Context c, Device d) { return deleteLocked(c, d); }\n")

DRIVER = """package dev.idroid.panel;

class DeleteBackfill {
    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    public static void main(String[] args) throws Exception {
        android.content.Context.files = new java.io.File(args[0]);
        android.content.Context context = new android.content.Context();
        Device device = Device.WATCH;
        java.io.File home = device.home(context);
        java.io.File root = new java.io.File(home, "root");
        java.io.File firmware = new java.io.File(home, "firmware");
        check(root.mkdirs(), "no root tree");
        check(firmware.mkdirs(), "no firmware tree");

        // The backfill did not stop, so nothing may move and the deletion is a failure.
        GuestFiles.backfillStops = false;
        boolean moved = Kernel.deleteForTest(context, device);
        check(!moved, "a deletion whose backfill never stopped reports success");
        check(root.exists(), "the root was moved under a writer");
        check(firmware.exists(), "another tree moved although nothing may move");

        // With the backfill stopped, the same trees do move and the deletion reports success.
        GuestFiles.backfillStops = true;
        check(Kernel.deleteForTest(context, device), "a deletion that could move everything reports failure");
        check(!root.exists() && !firmware.exists(), "the trees stayed after a deletion that reported success");
    }
}
"""


class DeleteBackfillTest(unittest.TestCase):
    def test_a_backfill_that_never_stops_stops_the_deletion(self):
        java, javac = shutil.which("java"), shutil.which("javac")
        if not java or not javac:
            self.skipTest("needs a JDK")
        kernel = (PANEL / "Kernel.java").read_text(encoding="utf-8")
        with tempfile.TemporaryDirectory() as work:
            src, files = Path(work) / "src", Path(work) / "files"
            files.mkdir()
            texts = dict(STUBS)
            texts["dev/idroid/panel/Kernel.java"] = (
                "package dev.idroid.panel; import android.content.Context; import java.io.File;\n"
                "class Kernel {\n" + "\n".join(block(kernel, part) for part in KERNEL_PARTS) + WRAPPER + "}\n")
            texts["dev/idroid/panel/DeleteBackfill.java"] = DRIVER
            for name, text in texts.items():
                path = src / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text, encoding="utf-8")
            subprocess.run([javac, "-encoding", "UTF-8", "-d", f"{work}/classes", *map(str, src.rglob("*.java"))], check=True)
            subprocess.run([java, "-cp", f"{work}/classes", "dev.idroid.panel.DeleteBackfill", str(files)],
                           check=True, timeout=60)


if __name__ == "__main__":
    unittest.main()
