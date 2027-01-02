# SPDX-License-Identifier: GPL-3.0-or-later
"""Host-side decision tests and integration checks for Mac rotation compatibility."""
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "app/src/dev/idroid/panel"


def source(name):
    return (SRC / name).read_text(encoding="utf-8")


class MacRotationStrategyTest(unittest.TestCase):
    def test_existing_mac_strategy_remains_the_default(self):
        prefs = source("MacDesktopPrefs.java")
        self.assertIn("MACOS(R.string.settings_mac_rotation_macos)", prefs)
        self.assertIn("getString(KEY_ROTATION_STRATEGY, MACOS.name())", prefs)
        self.assertIn("catch (IllegalArgumentException ignored)", prefs)

    def test_compatibility_mode_is_off_by_default_and_gates_strategy(self):
        prefs = source("MacDesktopPrefs.java")
        self.assertIn("getBoolean(KEY_ROTATION_COMPATIBILITY_ENABLED, false)", prefs)
        self.assertIn("MacDesktop.effectiveRotationStrategyName(", prefs)
        self.assertIn("RotationStrategy active(Context c)", prefs)

    def test_active_rotation_policy_reads_immutable_snapshot_without_kernel_lock(self):
        prefs = source("MacDesktopPrefs.java")
        active = re.search(
            r"static RotationStrategy active\(Context c\)\s*\{(?P<body>.*?)\n        \}",
            prefs, re.S,
        )
        self.assertIsNotNone(active)
        self.assertIn("BootedSettings.activeRotationSnapshot(c)", active.group("body"))
        self.assertNotIn("Kernel.running(", active.group("body"))
        self.assertNotIn("Kernel.running(", prefs)
        booted = source("BootedSettings.java")
        self.assertIn("private static volatile RotationSnapshot activeRotationSnapshot", booted)
        snapshot_reader = re.search(
            r"static RotationSnapshot activeRotationSnapshot\(Context c\)\s*\{(?P<body>.*?)\n    \}",
            booted, re.S,
        )
        self.assertIsNotNone(snapshot_reader)
        self.assertIn(
            "if (!booted.contains(sessionKey) || !booted.getBoolean(sessionKey, false)) return null;",
            snapshot_reader.group("body"),
        )
        self.assertIn("activeRotationSession", booted)
        self.assertIn("final String strategyName", booted)
        self.assertIn("BootedSettings.activeRotationSnapshot(c)", prefs)

    def test_active_snapshot_is_restored_on_reattach_and_cleared_on_failure_or_shutdown(self):
        kernel = source("Kernel.java")
        self.assertIn("BootedSettings.restoreActiveRotationSnapshot(c);", kernel)
        self.assertGreaterEqual(kernel.count("BootedSettings.clearActiveRotationSnapshot(c);"), 3)

    def test_compose_hides_strategy_choices_until_compatibility_is_enabled(self):
        page = source("DisplayPage.kt")
        self.assertIn("if (compatibilityEnabled) {", page)
        self.assertIn("text(R.string.settings_mac_rotation_strategy)", page)
        self.assertIn("add(ChoiceItem(", page)

    def test_apple_tv_scheme_requires_impact_confirmation_in_both_entry_paths(self):
        page = source("DisplayPage.kt")
        self.assertGreaterEqual(page.count("confirmAppleTvImpact {"), 2)
        self.assertIn("MacDesktopPrefs.RotationStrategy.saved(a) == MacDesktopPrefs.RotationStrategy.APPLE_TV", page)
        self.assertIn("settings_mac_rotation_apple_tv_impact_message", page)
        self.assertIn("setNegativeButton(android.R.string.cancel, null)", page)

    def test_new_guest_geometry_ignores_legacy_portrait_preference(self):
        device = source("Device.java")
        self.assertIn("MacDesktop.rotationUsesLocalPortrait(strategy.name()", device)
        page = source("DisplayPage.kt")
        self.assertIn("val portrait = MacDesktop.rotationUsesLocalPortrait(", page)
        self.assertIn("MacDesktop.resolveLocalGeometry(it, w, h, dpi, portrait)", page)

    def test_host_orientation_has_distinct_vision_and_apple_tv_policies(self):
        activity = source("MainActivity.java")
        self.assertIn(
            "strategy == MacDesktopPrefs.RotationStrategy.VISION_PRO) {\n"
            "            requested = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR;",
            activity,
        )
        self.assertIn(
            "strategy == MacDesktopPrefs.RotationStrategy.APPLE_TV) {\n"
            "            requested = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER;",
            activity,
        )

    def test_apple_tv_routes_by_process_and_connection_token_without_wrong_display_fallback(self):
        external = source("ExternalDisplay.java")
        self.assertIn("DISPLAY_CONNECTION_SESSION = UUID.randomUUID().toString()", external)
        self.assertIn("MacDesktop.matchesDisplayIdentity(targetIdentity, displayConnectionToken(c, d))", external)
        self.assertIn("displayConnectionTokens.remove(displayId)", external)
        self.assertIn("if (!ensureDisplayConnectionTracking(c.getApplicationContext())) return \"\";", external)
        self.assertRegex(
            external,
            re.compile(
                r"if \(MacDesktop\.rotationUsesSelectedDisplay\(strategy\.name\(\)\)\)\s*"
                r"return pickMacTargetDisplay\(activity, activityId,"
            ),
        )
        self.assertIn("if (targetConfigured || id == Display.DEFAULT_DISPLAY)", external)
        self.assertIn("static Display pickMacSessionDisplay(Context c)", external)

    def test_compose_page_allows_target_selection_and_warns_for_external_mode(self):
        page = source("DisplayPage.kt")
        external = source("ExternalDisplay.java")
        self.assertIn("ExternalDisplay.presentationDisplays(a)", page)
        self.assertIn("val targetConnectionTokens = targetDisplays.map", page)
        self.assertIn("MacDesktopPrefs.setTargetDisplay(a, display.displayId, token)", page)
        self.assertIn("MacDesktopPrefs.setTargetDisplay(a, -1, null)", page)
        self.assertIn("MacDesktop.showRotationExternalWarning(compatibilityEnabled, externalDisplayMode)", page)
        self.assertIn("text(R.string.settings_mac_rotation_external_warning)", page)
        self.assertIn("enabled = !orientationManaged", page)
        self.assertIn("enabled = elsewhere == null && !targetControlsResolution", page)
        self.assertIn("static List<Display> presentationDisplays(Context c)", external)

    def test_rotation_preferences_are_counted_as_boot_pending(self):
        booted = source("BootedSettings.java")
        self.assertIn('now.put("rotationStrategy",', booted)
        self.assertIn('now.put("rotationTargetConnectionToken",', booted)
        self.assertIn('"activeRotationTargetConnectionToken"', booted)
        self.assertNotIn('now.put("rotationCompatibility",', booted)

    def test_running_mac_orientation_and_refresh_rate_use_boot_snapshot(self):
        activity = source("MainActivity.java")
        gpu = source("Gpu.java")
        external = source("ExternalDisplay.java")
        self.assertIn("MacDesktopPrefs.RotationStrategy.active(this)", activity)
        self.assertIn("MacDesktopPrefs.RotationStrategy.active(activity)", external)
        self.assertIn("ExternalDisplay.pickMacSessionDisplay(c)", gpu)
        self.assertIn("BootedSettings.activeRotationSnapshot(c)", source("MacDesktopPrefs.java"))
        self.assertIn('booted.getString(key(c, "activeRotationTargetConnectionToken")', source("BootedSettings.java"))

    def test_target_clear_and_restart_policy_ignore_inactive_preferences(self):
        page = source("DisplayPage.kt")
        policy = source("MacDesktop.java")
        booted = source("BootedSettings.java")
        self.assertIn("MacDesktop.selectedDisplayChoiceIndex(", page)
        self.assertIn("if (!hasDisplayIdentity(savedIdentity) || connectedIdentities == null) return -1;", policy)
        self.assertRegex(
            booted,
            re.compile(
                r'now\.put\("rotationTargetConnectionToken",\s*'
                r'MacDesktop\.rotationTargetConnectionToken\(\s*strategy\.name\(\),\s*'
                r'MacDesktopPrefs\.targetDisplayConnectionToken\(c\)\)\);'
            ),
        )

    def test_no_android_display_unique_id_api_calls_remain(self):
        source_text = "\n".join(
            path.read_text(encoding="utf-8")
            for path in SRC.rglob("*")
            if path.suffix in {".java", ".kt"}
        )
        self.assertNotRegex(source_text, r"(?:\.getUniqueId\s*\(|\.uniqueId\b)")

    def test_host_java_rotation_decisions_execute_without_android_sdk(self):
        if not shutil.which("javac") or not shutil.which("java"):
            self.skipTest("requires JDK")
        with tempfile.TemporaryDirectory() as out:
            subprocess.run(
                ["javac", "--release", "8", "-encoding", "UTF-8", "-d", out,
                 str(SRC / "MacDesktop.java"), str(ROOT / "tests/android/MacDesktopTest.java")],
                check=True, cwd=ROOT, timeout=60,
            )
            subprocess.run(
                ["java", "-cp", out, "dev.idroid.panel.MacDesktopTest"],
                check=True, cwd=ROOT, timeout=30,
            )

    def test_requested_simplified_chinese_help_text_is_exact(self):
        strings = (ROOT / "app/res/values-zh/strings.xml").read_text(encoding="utf-8")
        self.assertIn(
            '<string name="settings_mac_rotation_compatibility_mode">显示方向兼容模式</string>', strings
        )
        self.assertIn(
            '<string name="settings_mac_rotation_strategy_detail">'
            "用于解决部分设备的旋转兼容问题，可在此切换显示策略。"
            "</string>",
            strings,
        )
        self.assertIn("guest 画面会路由到所选外屏", strings)
        self.assertIn("不会自动改投其他屏幕", strings)


if __name__ == "__main__":
    unittest.main()
