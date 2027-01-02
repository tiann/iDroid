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
        reader = (source[source.index("static bool cf_truthy("):source.index("// Gives the kernel the proxy settings")] +
                  source[source.index("enum ProxyReadStatus {"):source.index("static CFDictionaryRef global_proxy_dictionary")])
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

    def test_settings_for_the_kernel(self):
        source = (Path(__file__).resolve().parents[2] / "guest/dns/idroid-dns.c").read_text()
        maker = source[source.index("static bool cf_truthy("):source.index("static void hand_over_proxy(")]
        with tempfile.TemporaryDirectory() as folder:
            exe = Path(folder) / "dns-proxy-agent"
            program = "#include <CoreFoundation/CoreFoundation.h>\n" + maker + r"""
int main(void) {
    static UInt8 in[65536];
    CFDataRef raw = CFDataCreate(NULL, in, (CFIndex)fread(in, 1, sizeof in, stdin));
    CFPropertyListRef proxies = CFDataGetLength(raw)
        ? CFPropertyListCreateWithData(NULL, raw, kCFPropertyListImmutable, NULL, NULL) : NULL;
    CFDataRef data = proxy_agent_data(proxies);
    if (!data) return 1;
    fwrite(CFDataGetBytePtr(data), 1, (size_t)CFDataGetLength(data), stdout);
    return 0;
}
"""
            subprocess.run(["cc", "-x", "c", "-", "-framework", "CoreFoundation", "-o", exe],
                           input=program, text=True, check=True)

            def made(proxies):
                given = b"" if proxies is None else plistlib.dumps(proxies)
                return subprocess.run([exe], input=given, capture_output=True, check=True, timeout=5).stdout

            general = {"HTTPSEnable": 1, "HTTPSProxy": "127.0.0.1", "HTTPSPort": 10901,
                       "ExceptionsList": ["*.local"]}
            scoped = {"__SCOPED__": {"en0": general}, "__SERVICES__": {}, "__SUPPLEMENTAL__": []}
            data = made({**general, **scoped})
            self.assertTrue(data.startswith(b"bplist00"))
            self.assertEqual(plistlib.loads(data), [general])
            self.assertEqual(made({**general, "HTTPSEnable": 0, **scoped}), b"")
            self.assertEqual(made({}), b"")
            self.assertEqual(made(["invalid"]), b"")
            self.assertEqual(made(None), b"")

    def test_hand_over(self):
        source = (Path(__file__).resolve().parents[2] / "guest/dns/idroid-dns.c").read_text()
        code = source[source.index("static bool cf_truthy("):source.index("enum ProxyReadStatus {")]
        code = code[:code.rindex("#if !defined(IDROID_DNS_MAC)")]
        program = r"""
#include <CoreFoundation/CoreFoundation.h>
#include <errno.h>
#define PROXY_KEY "proxies"
enum { kScStatusNoKey = 1004 };
typedef void* SCDynamicStoreRef;
static int port, calls, clears, fails, fail_with;  // the next `fails` writes fail
static int sc_error(void) { return kScStatusNoKey; }
static CFPropertyListRef store_copy(SCDynamicStoreRef store, CFStringRef key) {
    (void)store; (void)key;
    if (!port) return NULL;
    CFNumberRef n = CFNumberCreate(NULL, kCFNumberIntType, &port);
    const void* keys[] = {CFSTR("HTTPEnable"), CFSTR("HTTPPort")}, * values[] = {kCFBooleanTrue, n};
    CFDictionaryRef d = CFDictionaryCreate(NULL, keys, values, 2, &kCFTypeDictionaryKeyCallBacks,
                                           &kCFTypeDictionaryValueCallBacks);
    CFRelease(n);
    return d;
}
static int fake_sysctl(const char* name, void* old, size_t* old_size, void* data, size_t size) {
    (void)name; (void)old; (void)old_size; (void)data;
    calls++;
    if (!size) clears++;
    if (fails && (fail_with != E2BIG || size)) { fails--; errno = fail_with; return -1; }
    return 0;
}
#define sysctlbyname fake_sysctl
""" + code + r"""
static int look(int want_calls, int want_clears) {
    calls = clears = 0;
    hand_over_proxy(NULL);
    return calls == want_calls && clears == want_clears;
}
int main(void) {
    port = 1;
    if (!look(1, 0) || !look(0, 0)) return 1;  // given once
    port = 2; fails = 1; fail_with = EPERM;
    if (!look(2, 1)) return 2;                 // refused: the old ones are cleared
    if (!look(1, 0) || !look(0, 0)) return 3;  // tried again, and then it is given
    port = 3; fails = 1; fail_with = E2BIG;
    if (!look(2, 1) || !look(0, 0)) return 4;  // too long stays so
    port = 0; fails = 1; fail_with = EPERM;
    if (!look(1, 1) || !look(1, 1) || !look(0, 0)) return 5;  // a clear is tried again too
    return 0;
}
"""
        with tempfile.TemporaryDirectory() as folder:
            exe = Path(folder) / "dns-hand-over"
            subprocess.run(["cc", "-x", "c", "-", "-framework", "CoreFoundation", "-o", exe],
                           input=program, text=True, check=True)
            self.assertEqual(subprocess.run([exe], timeout=5, stderr=subprocess.DEVNULL).returncode, 0)

    def test_signed_to_write(self):
        # The daemon of its own on a Mac, and the one that has this code in it elsewhere.
        root = Path(__file__).resolve().parents[2]
        for name in ("guest/dns/idroid-dns.entitlements", "guest/daemon/Configuration/VPhoneDaemon.entitlements"):
            self.assertIs(plistlib.loads((root / name).read_bytes()).get("dev.idroid.proxy.write"), True, name)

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
