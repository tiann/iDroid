# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the daemon's UDP replies with a counting Android resolver substitute."""
from pathlib import Path
import subprocess
import tempfile
import unittest


class LocalhostTest(unittest.TestCase):
    def test_loopback_and_label_boundaries(self):
        src = (Path(__file__).resolve().parents[2] / "guest/dns/idroid-dns.c").read_text()
        helpers = src[src.index("enum { kTypeA ="):src.index("static void answer(")]
        udp = src[src.index("enum { kDnsHeader ="):src.index("static int serve_queries(void) {")]
        code = r"""
#include <arpa/inet.h>
#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#include <strings.h>
static int calls;
static int lookup(const char *key, void *out, size_t *len, void *name, size_t n) {
    assert(!strcmp(key, "net.idroid.resolve4") && *len >= 4);
    ++calls;
    uint32_t ip = htonl(0xc000020b);
    memcpy(out, &ip, 4);
    *len = 4;
    return 0;
}
static unsigned char response[512];
static size_t size;
#define sysctlbyname lookup
#define sendto(fd, buf, len, flags, addr, n) memcpy(response, buf, size = (len))
""" + helpers + udp + r"""
static void check(const char *labels, int type, const char *expected, int lookups) {
    struct Query q = {.len = 12};
    q.packet[5] = 1;
    memcpy(q.packet + q.len, labels, strlen(labels) + 1);
    q.len += strlen(labels) + 1;
    q.packet[q.len + 1] = type;
    q.packet[q.len + 3] = 1;
    q.len += 4;
    calls = size = 0;
    reply(&q);
    assert(calls == lookups && size >= q.len && !(response[3] & 15));
    assert(response[7] == (expected != NULL));
    if (!expected) { assert(size == q.len); return; }
    unsigned char ip[16];
    int len = type == 1 ? 4 : 16;
    assert(inet_pton(type == 1 ? AF_INET : AF_INET6, expected, ip) == 1);
    assert(size == q.len + 12 + len && response[q.len + 3] == type && response[q.len + 11] == len);
    assert(!memcmp(response + q.len + 12, ip, len));
}
int main(void) {
    assert(localhost_name("localhost", 9));
    check("\011LOCALHOST", 1, "127.0.0.1", 0);
    check("\003app\011localhost", 28, "::1", 0);
    check("\011localhost", 65, NULL, 0);
    check("\014notlocalhost", 1, "192.0.2.11", 1);
    check("\011localhost\007example", 28, NULL, 0);
}
"""
        with tempfile.TemporaryDirectory() as folder:
            exe = Path(folder) / "dns-localhost"
            subprocess.run(["cc", "-std=c11", "-x", "c", "-", "-o", exe],
                           input=code, text=True, check=True)
            subprocess.run([exe], check=True, timeout=5)


if __name__ == "__main__":
    unittest.main()
