# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise Setup and Kernel's boot decision up to the point a new guest would start."""
import unittest

from test_panel_fallback_publication import block
from test_setup_property import SETUP_JAVA, STUBS, main_compile_check


KERNEL = """\
// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;
import android.content.Context;
import java.io.File;

final class Kernel {
    static boolean installed = true, socket, gpuRequired, visionPrepFailed;
    static int boots, reconnects, links;
    static Thread process;
    static File home(Context c) { return new File("."); }
    static boolean hasFirmware(Context c) { return installed; }
    static boolean runsWithoutHandle(Context c) { return socket; }
    static void reattach(Context c, File marker) { reconnects++; }

    static class FirmwareInstall {
        static boolean cleanupPending(File f) { return false; }
        static void finishCleanup(Device d, File f) {}
    }
    static class GuestAirDrop { static void start(Context c) {} }
    static class WifiLink { static void start(Context c) {} }
    static class ExitReport { static void finish() {} }
    static class NetworkLink { static void start(Context c, File f, boolean bridge) { links++; } }
    static class AndroidFolder { static void start(Context c, Device d) { links++; } }
    static String activeMacPanelSpec, CLOCK_BOOT = "clock";
    static String savedMacPanelSpec(Context c) { return ""; }
    static void resumeClockRelay(Context c, File f) {}
    static Object video;
    static class VideoDecoderLink { static Object reattach(File f, boolean mac) { return null; } }

    __STATE__
    __BOOT__
        boots++;
        return State.RUNNING;
    }
}
"""

DRIVER = """\
// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;
import android.content.Context;
import android.content.SharedPreferences;
import java.util.HashMap;

class SetupPropertyTest extends Context implements SharedPreferences, SharedPreferences.Editor {
    final HashMap<String, Boolean> prefs = new HashMap<>();
    public SharedPreferences getSharedPreferences(String name, int mode) { return this; }
    public boolean getBoolean(String k, boolean def) { return prefs.getOrDefault(k, def); }
    public Editor edit() { return this; }
    public Editor putBoolean(String k, boolean v) { prefs.put(k, v); return this; }
    public Editor remove(String k) { prefs.remove(k); return this; }
    public void apply() {}

    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) throws java.io.IOException {
        android.os.Build.VERSION.SDK_INT = 30;  // no phantom process limit
        SetupPropertyTest old = new SetupPropertyTest();
        old.putBoolean("done", true);  // as persisted by the version without the warning
        Device.selected = Device.VISION;
        check(!Setup.needed(old), "must reach boot thread for reconnect check");
        Kernel.process = Thread.currentThread();
        check(Kernel.boot(old, false) == Kernel.State.RUNNING, "live process");
        Kernel.process = null;
        Kernel.socket = true;
        check(Kernel.boot(old, false) == Kernel.State.RUNNING && Kernel.reconnects == 1, "live socket");
        Kernel.socket = false;
        int links = Kernel.links;
        check(Kernel.boot(old, false) == Kernel.State.NEEDS_SETUP, "first cold launch");
        check(Kernel.boot(old, false) == Kernel.State.NEEDS_SETUP, "left guide without tapping Start");
        Device.selected = Device.PHONE;
        Setup.markDone(old, Device.PHONE);
        check(!Setup.needsVisionGuide(old), "phone unaffected");
        Device.selected = Device.VISION;
        check(Kernel.boot(old, false) == Kernel.State.NEEDS_SETUP, "switched back to installed visionOS");
        check(Kernel.boots == 0 && Kernel.links == links, "no new guest or links before Start");
        Setup.markDone(old, Device.VISION);
        check(Kernel.boot(old, false) == Kernel.State.RUNNING && Kernel.boots == 1, "accepted");
        check(Kernel.boot(old, false) == Kernel.State.RUNNING && Kernel.boots == 2, "only once");

        SetupPropertyTest fresh = new SetupPropertyTest();
        Kernel.installed = false;
        check(Setup.needed(fresh) && !Setup.needsVisionGuide(fresh), "firmware required");
        Kernel.installed = true;
        check(Setup.needed(fresh) && Setup.needsVisionGuide(fresh), "warning on first install");
        check(Kernel.boot(fresh, false) == Kernel.State.NEEDS_SETUP, "no startup before first Start");
        java.io.File script = new java.io.File(Kernel.home(fresh), "setup-by-script");
        check(script.createNewFile() && !Setup.needed(fresh), "script bypasses onboarding");
        check(Kernel.boot(fresh, false) == Kernel.State.NEEDS_SETUP, "script cannot dismiss warning");
        check(script.delete(), "remove script marker");
        Setup.markDone(fresh, Device.VISION);
        check(!Setup.needed(fresh) && Kernel.boot(fresh, false) == Kernel.State.RUNNING,
                "fresh install already saw the warning");
    }
}
"""


class VisionSetupTest(unittest.TestCase):
    def test_upgrade_and_reconnect(self):
        kernel = (SETUP_JAVA.parent / "Kernel.java").read_text()
        boot = block(kernel, "private static State boot(Context c, boolean safe)")
        boot = boot[:boot.index("WifiLink.stop();")].replace("private static", "static", 1)
        stubs = STUBS.copy()
        stubs["dev/idroid/panel/Kernel.java"] = KERNEL.replace(
            "__STATE__", block(kernel, "enum State")).replace("__BOOT__", boot)
        result = main_compile_check(SETUP_JAVA, DRIVER, stubs)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
