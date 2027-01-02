# SPDX-License-Identifier: GPL-3.0-or-later
"""Verify BluetoothAapChannel requires an Apple AAP UUID and never classifies by device name alone."""

from pathlib import Path
import subprocess
import tempfile
import unittest

PANEL = Path(__file__).resolve().parents[2] / "app/src/dev/idroid/panel"

STUBS = {
    "android.bluetooth.BluetoothDevice": """
        private final android.os.ParcelUuid[] uuids;
        private final String name;
        public BluetoothDevice(android.os.ParcelUuid[] uuids, String name) {
            this.uuids = uuids;
            this.name = name;
        }
        public android.os.ParcelUuid[] getUuids() { return uuids; }
        public String getName() { return name; }
    """,
    "android.bluetooth.BluetoothSocket": """
        public static final int TYPE_L2CAP = 3;
        public void connect() throws java.io.IOException {}
        public java.io.InputStream getInputStream() throws java.io.IOException { return null; }
        public java.io.OutputStream getOutputStream() throws java.io.IOException { return null; }
        public void close() throws java.io.IOException {}
    """,
    "android.os.Build": """
        public static final class VERSION { public static int SDK_INT = 37; }
    """,
    "android.os.ParcelUuid": """
        private final java.util.UUID uuid;
        public ParcelUuid(java.util.UUID uuid) { this.uuid = uuid; }
        public java.util.UUID getUuid() { return uuid; }
    """,
    "android.util.Log": """
        public static int i(String tag, String msg) { return 0; }
        public static int w(String tag, String msg) { return 0; }
    """,
    "org.lsposed.hiddenapibypass.HiddenApiBypass": """
        public static boolean addHiddenApiExemptions(String... prefixes) { return true; }
        public static java.util.List<java.lang.reflect.Executable> getDeclaredMethods(Class<?> c) {
            return java.util.Collections.emptyList();
        }
        public static Object invoke(Class<?> c, Object target, String method, Object... args) { return null; }
    """,
    "dev.idroid.panel.BluetoothSink": """
        static final int MTU = 1000;
        interface AapListener {
            void onAapConnectResult(boolean connected);
            void onAapPacket(byte[] payload);
            void onAapClosed();
        }
        interface AapBridge {
            void open(AapListener listener);
            void send(byte[] payload) throws java.io.IOException;
            void close();
        }
    """,
}

DRIVER = """package dev.idroid.panel;

import android.bluetooth.BluetoothDevice;
import android.os.Build;
import android.os.ParcelUuid;
import java.util.UUID;

public final class BluetoothAapChannelTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) {
        ParcelUuid a2dp = new ParcelUuid(UUID.fromString("0000110b-0000-1000-8000-00805f9b34fb"));
        ParcelUuid avrcp = new ParcelUuid(UUID.fromString("0000110e-0000-1000-8000-00805f9b34fb"));
        ParcelUuid aap = new ParcelUuid(BluetoothAapChannel.AAP_UUID);
        ParcelUuid aapRev = new ParcelUuid(BluetoothAapChannel.AAP_UUID_REVERSED);

        // Non-Apple headsets named "AirPods" / "AirPods Pro" / "Beats" without AAP UUID must be rejected.
        Build.VERSION.SDK_INT = 37;
        BluetoothDevice fakeAirPods = new BluetoothDevice(new ParcelUuid[]{a2dp, avrcp}, "AirPods Pro");
        check(!BluetoothAapChannel.supportsAap(fakeAirPods), "non-Apple named AirPods Pro rejected");
        check(BluetoothAapChannel.inferAppleProductId(fakeAirPods) == 0, "non-Apple named AirPods Pro pid=0");

        BluetoothDevice fakeBeats = new BluetoothDevice(new ParcelUuid[0], "Beats Studio");
        check(!BluetoothAapChannel.supportsAap(fakeBeats), "non-Apple named Beats with empty UUIDs rejected");
        check(BluetoothAapChannel.inferAppleProductId(fakeBeats) == 0, "non-Apple named Beats pid=0");

        BluetoothDevice nullUuids = new BluetoothDevice(null, "AirPods");
        check(!BluetoothAapChannel.supportsAap(nullUuids), "device named AirPods with null UUIDs rejected");
        check(BluetoothAapChannel.inferAppleProductId(nullUuids) == 0, "device with null UUIDs pid=0");

        // Real Apple devices advertising AAP UUID (canonical or reversed) use name only as a model hint.
        BluetoothDevice pro = new BluetoothDevice(new ParcelUuid[]{a2dp, aap}, "My AirPods Pro");
        check(BluetoothAapChannel.supportsAap(pro), "canonical AAP UUID accepted");
        check(BluetoothAapChannel.inferAppleProductId(pro) == 0x2014, "AirPods Pro PID hint");

        BluetoothDevice max = new BluetoothDevice(new ParcelUuid[]{aapRev}, "AirPods Max");
        check(BluetoothAapChannel.supportsAap(max), "reversed AAP UUID accepted");
        check(BluetoothAapChannel.inferAppleProductId(max) == 0x200A, "AirPods Max PID hint");

        BluetoothDevice beats = new BluetoothDevice(new ParcelUuid[]{aap}, "Beats Fit");
        check(BluetoothAapChannel.inferAppleProductId(beats) == 0x2012, "Beats PID hint");

        BluetoothDevice std = new BluetoothDevice(new ParcelUuid[]{aap}, "AirPods");
        check(BluetoothAapChannel.inferAppleProductId(std) == 0x2013, "AirPods PID hint");

        BluetoothDevice renamedApple = new BluetoothDevice(new ParcelUuid[]{aap}, "Custom Headset");
        check(BluetoothAapChannel.supportsAap(renamedApple), "renamed Apple headset with AAP UUID still supported");
        check(BluetoothAapChannel.inferAppleProductId(renamedApple) == 0x2014, "default Apple PID hint");

        // Below Android 17 (API 37), AAP must stay disabled even when AAP UUID is present.
        Build.VERSION.SDK_INT = 36;
        check(!BluetoothAapChannel.supportsAap(pro), "API 36 disables AAP");
        check(BluetoothAapChannel.inferAppleProductId(pro) == 0, "API 36 returns pid=0");

        System.out.println("BluetoothAapChannelTest: ok");
    }
}
"""


def write_stub(root: Path, fqcn: str, body: str) -> None:
    parts = fqcn.split(".")
    pkg = ".".join(parts[:-1])
    cls = parts[-1]
    out = root / Path(*parts[:-1]) / f"{cls}.java"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(f"package {pkg};\npublic class {cls} {{\n{body}\n}}\n", encoding="utf-8")


class BluetoothAapClassificationTest(unittest.TestCase):
    def test_requires_aap_uuid_not_name(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            src = root / "src"
            out = root / "out"
            out.mkdir()
            for fqcn, body in STUBS.items():
                write_stub(src, fqcn, body)
            driver = src / "dev/idroid/panel/BluetoothAapChannelTest.java"
            driver.parent.mkdir(parents=True, exist_ok=True)
            driver.write_text(DRIVER, encoding="utf-8")
            java_files = [str(p) for p in src.rglob("*.java")]
            java_files.append(str(PANEL / "BluetoothAapChannel.java"))
            comp = subprocess.run(
                ["javac", "--release", "8", "-Xlint:all", "-Xlint:-options",
                 "-encoding", "UTF-8", "-d", str(out), *java_files],
                capture_output=True, text=True,
            )
            self.assertEqual(comp.returncode, 0, comp.stdout + comp.stderr)
            run = subprocess.run(
                ["java", "-cp", str(out), "dev.idroid.panel.BluetoothAapChannelTest"],
                capture_output=True, text=True, timeout=15,
            )
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)


if __name__ == "__main__":
    unittest.main()
