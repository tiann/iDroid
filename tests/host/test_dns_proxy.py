# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the iOS daemon's proxy reader against temporary SystemConfiguration plists."""
from pathlib import Path
import plistlib
import subprocess
import sys
import tempfile
import unittest


@unittest.skipUnless(sys.platform == "darwin", "requires CoreFoundation")
class DnsProxyTest(unittest.TestCase):
    def test_service_selection(self):
        source = (Path(__file__).resolve().parents[2] / "guest/dns/idroid-dns.c").read_text()
        reader = source[source.index("enum ProxyReadStatus {"):source.index("static CFDictionaryRef global_proxy_dictionary")]
        path = "/private/var/preferences/SystemConfiguration/preferences.plist"
        self.assertEqual(reader.count(path), 1)
        with tempfile.TemporaryDirectory() as folder:
            prefs = Path(folder) / "preferences.plist"
            exe = Path(folder) / "dns-proxy"
            program = "#include <CoreFoundation/CoreFoundation.h>\n" + reader.replace(path, str(prefs)) + r"""
int main(void) {
    CFDictionaryRef proxies = NULL;
    enum ProxyReadStatus status = read_preferences_proxies(&proxies);
    if ((status == kProxyReadEnabled) != (proxies != NULL)) return 1;
    if (proxies) CFRelease(proxies);
    printf("%d\n", status);
}
"""
            subprocess.run(["cc", "-fblocks", "-x", "c", "-", "-framework", "CoreFoundation", "-o", exe],
                           input=program, text=True, check=True)
            wifi = {"Interface": {"DeviceName": "en0"}, "Proxies": {"HTTPEnable": 1}}
            services = {"wifi": wifi, "cell": {"Interface": {"DeviceName": "pdp_ip0"}},
                        "dev.idroid.en0": {"Interface": {"DeviceName": "en0"}}}
            order = ["dev.idroid.en0", "missing", "cell", "wifi"]

            def check(expected, current="/Sets/home", service_order=order):
                ipv4 = {"ServiceOrder": service_order}
                prefs.write_bytes(plistlib.dumps({
                    "CurrentSet": current, "NetworkServices": services,
                    "Sets": {"home": {"Network": {"Global": {"IPv4": ipv4}}}},
                }, fmt=plistlib.FMT_BINARY))
                result = subprocess.check_output([exe], text=True, timeout=5)
                self.assertEqual(int(result), expected, (current, service_order))

            check(1)
            check(-1, current=42)
            check(-1, current="/Sets/unknown")
            check(-1, service_order="wifi")
            check(-1, service_order=[42])
            check(-1, current="bad/Sets/home")
            check(0, service_order=["cell"])
            check(0, service_order=[])
            wifi["Proxies"] = "invalid"
            check(-1)
            wifi["Proxies"] = {"HTTPEnable": 0}
            check(0)
            del wifi["Proxies"]
            check(0)

    def test_mac_service_id_selection(self):
        source = (Path(__file__).resolve().parents[2] / "guest/dns/idroid-dns.c").read_text()
        reader = source[source.index("static CFStringRef mac_en0_service_id("):source.index("#endif  // defined(IDROID_DNS_MAC)")]
        path = "/Library/Preferences/SystemConfiguration/preferences.plist"
        self.assertEqual(reader.count(path), 1)
        with tempfile.TemporaryDirectory() as folder:
            prefs = Path(folder) / "preferences.plist"
            exe = Path(folder) / "dns-mac-service-id"
            program = (
                '#include <CoreFoundation/CoreFoundation.h>\n'
                '#include <stdio.h>\n'
                '#define DEFAULT_SERVICE_ID "dev.idroid.en0"\n'
                + reader.replace(path, str(prefs))
                + r"""
int main(void) {
    CFStringRef id = read_mac_en0_service_id();
    char buf[128] = {0};
    if (!id || !CFStringGetCString(id, buf, sizeof buf, kCFStringEncodingUTF8)) return 1;
    CFRelease(id);
    printf("%s\n", buf);
    return 0;
}
"""
            )
            subprocess.run(["cc", "-fblocks", "-x", "c", "-", "-framework", "CoreFoundation", "-o", exe],
                           input=program, text=True, check=True)
            services = {
                "E7D79B97-E677-4384-8837-16B54F605CA4": {"Interface": {"DeviceName": "en0"}},
                "cell": {"Interface": {"DeviceName": "pdp_ip0"}},
                "dev.idroid.en0": {"Interface": {"DeviceName": "en0"}},
            }
            order = ["dev.idroid.en0", "missing", "cell", "E7D79B97-E677-4384-8837-16B54F605CA4"]

            def check(expected, current="/Sets/home", service_order=order):
                ipv4 = {"ServiceOrder": service_order}
                prefs.write_bytes(plistlib.dumps({
                    "CurrentSet": current, "NetworkServices": services,
                    "Sets": {"home": {"Network": {"Global": {"IPv4": ipv4}}}},
                }, fmt=plistlib.FMT_BINARY))
                result = subprocess.check_output([exe], text=True, timeout=5).strip()
                self.assertEqual(result, expected, (current, service_order))

            check("E7D79B97-E677-4384-8837-16B54F605CA4")
            check("dev.idroid.en0", current=42)
            check("dev.idroid.en0", current="/Sets/unknown")
            check("dev.idroid.en0", service_order="wifi")
            check("dev.idroid.en0", service_order=[42])
            check("dev.idroid.en0", current="bad/Sets/home")
            check("dev.idroid.en0", service_order=["cell"])
            check("dev.idroid.en0", service_order=[])
            services["off"] = {"Interface": {"DeviceName": "en0"}, "__INACTIVE__": 1}
            check("E7D79B97-E677-4384-8837-16B54F605CA4", service_order=["off", *order])
            check("dev.idroid.en0", service_order=["off"])
            prefs.unlink()
            self.assertEqual(subprocess.check_output([exe], text=True, timeout=5).strip(), "dev.idroid.en0")


if __name__ == "__main__":
    unittest.main()
