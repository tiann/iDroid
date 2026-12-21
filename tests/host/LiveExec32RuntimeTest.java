// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class LiveExec32RuntimeTest {
    public static void main(String[] args) throws Exception {
        testParseRamdiskInfo();
        testParsePrepareOutput();
        testIsInstalled();
        testDownloadRamdiskDeflatedAndStored();
        testDownloadRamdiskCacheHitAndMismatch();
        System.out.println("LiveExec32RuntimeTest: OK");
    }

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        StringBuilder sb = new StringBuilder(64);
        for (byte b : md.digest(data)) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private static void testParseRamdiskInfo() throws Exception {
        String s1 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String s2 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        LiveExec32Runtime.RamdiskInfo info = LiveExec32Runtime.parseRamdiskInfo(
                "058-75249-062.dmg\t" + s1 + "\t" + s2 + "\thttp://appldnld.apple.com/test.ipsw\n");
        check("058-75249-062.dmg".equals(info.member), "member");
        check(s1.equals(info.sha256), "sha256");
        check(s2.equals(info.payloadSha256), "payloadSha256");
        check("http://appldnld.apple.com/test.ipsw".equals(info.url), "url");

        boolean failed = false;
        try {
            LiveExec32Runtime.parseRamdiskInfo("bad\tshort\tline\n");
        } catch (IOException expected) {
            failed = true;
        }
        check(failed, "expected IOException for malformed ramdisk-info");
    }

    private static void testParsePrepareOutput() {
        LiveExec32Runtime.PrepareResult r1 = LiveExec32Runtime.parsePrepareOutput(0, "prepared\tarmv7\n", "");
        check(r1.status == LiveExec32Runtime.PrepareResult.Status.PREPARED, "prepared");
        check("armv7".equals(r1.detail), "detail");

        LiveExec32Runtime.PrepareResult r2 = LiveExec32Runtime.parsePrepareOutput(0, "skipped\tnative\n", "");
        check(r2.status == LiveExec32Runtime.PrepareResult.Status.SKIPPED, "skipped");

        LiveExec32Runtime.PrepareResult r3 = LiveExec32Runtime.parsePrepareOutput(1, "error\tencrypted\n", "");
        check(r3.status == LiveExec32Runtime.PrepareResult.Status.ENCRYPTED, "encrypted");

        LiveExec32Runtime.PrepareResult r4 = LiveExec32Runtime.parsePrepareOutput(1, "", "boom");
        check(r4.status == LiveExec32Runtime.PrepareResult.Status.FAILED, "failed");
        check("boom".equals(r4.detail), "failed detail");
    }

    private static void testIsInstalled() throws Exception {
        Path tmp = Files.createTempDirectory("lc32-inst-");
        try {
            File root = tmp.resolve("root").toFile();
            check(!LiveExec32Runtime.isInstalled(root), "empty root must not be installed");
            File rt = LiveExec32Runtime.runtimeDir(root);
            String[] files = {
                "Info.plist",
                "LiveExec32",
                "Frameworks/LiveExec32Shared.framework/LiveExec32Shared",
                "RootFS/usr/lib/dyld",
                "RootFS/System/Library/Frameworks/LC32.framework/LC32",
            };
            for (String rel : files) {
                File f = new File(rt, rel);
                f.getParentFile().mkdirs();
                Files.write(f.toPath(), "x".getBytes(StandardCharsets.UTF_8));
            }
            check(LiveExec32Runtime.isInstalled(root), "complete runtime must be installed");
            File marker = new File(root.getParentFile(), LiveExec32Runtime.INSTALLING_MARKER);
            marker.createNewFile();
            check(!LiveExec32Runtime.isInstalled(root), "installing marker must hide runtime");
            marker.delete();
        } finally {
            LiveExec32Runtime.deleteRecursively(tmp.toFile());
        }
    }

    private static byte[] buildZip(String member, byte[] payload, int method) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            ZipEntry dummy = new ZipEntry("BuildManifest.plist");
            zos.putNextEntry(dummy);
            zos.write("<plist/>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            ZipEntry e = new ZipEntry(member);
            e.setMethod(method);
            if (method == ZipEntry.STORED) {
                e.setSize(payload.length);
                e.setCompressedSize(payload.length);
                java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                crc.update(payload);
                e.setCrc(crc.getValue());
            }
            zos.putNextEntry(e);
            zos.write(payload);
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static void testDownloadRamdiskDeflatedAndStored() throws Exception {
        byte[] payload = "LiveExec32-Mock-iOS-10.3.3-Ramdisk-Payload-Data-0123456789".getBytes(StandardCharsets.UTF_8);
        String wantSha = sha256Hex(payload);
        for (int method : new int[] { ZipEntry.DEFLATED, ZipEntry.STORED }) {
            byte[] zipBytes = buildZip("058-75249-062.dmg", payload, method);
            AtomicInteger requests = new AtomicInteger();
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/test.ipsw", ex -> {
                requests.incrementAndGet();
                String range = ex.getRequestHeaders().getFirst("Range");
                if ("HEAD".equals(ex.getRequestMethod())) {
                    ex.getResponseHeaders().set("Content-Length", String.valueOf(zipBytes.length));
                    ex.sendResponseHeaders(200, -1);
                } else if (range != null && range.startsWith("bytes=")) {
                    String[] parts = range.substring(6).split("-");
                    int start = Integer.parseInt(parts[0]);
                    int end = Math.min(zipBytes.length - 1, Integer.parseInt(parts[1]));
                    int len = end - start + 1;
                    ex.getResponseHeaders().set("Content-Range",
                            "bytes " + start + "-" + end + "/" + zipBytes.length);
                    ex.sendResponseHeaders(206, len);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write(zipBytes, start, len);
                    }
                } else {
                    ex.sendResponseHeaders(200, zipBytes.length);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write(zipBytes);
                    }
                }
                ex.close();
            });
            server.start();
            Path tmp = Files.createTempDirectory("lc32-dl-");
            try {
                String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/test.ipsw";
                File dest = tmp.resolve("058-75249-062.dmg").toFile();
                LiveExec32Runtime.downloadRamdisk(url, "058-75249-062.dmg", wantSha,
                        dest, "Test/1.0", null, new AtomicBoolean());
                check(Arrays.equals(payload, Files.readAllBytes(dest.toPath())),
                        "downloaded payload mismatch for method " + method);
                check(requests.get() > 0, "expected HTTP requests");
            } finally {
                server.stop(0);
                LiveExec32Runtime.deleteRecursively(tmp.toFile());
            }
        }
    }

    private static void testDownloadRamdiskCacheHitAndMismatch() throws Exception {
        byte[] payload = "cached-ramdisk-content".getBytes(StandardCharsets.UTF_8);
        String wantSha = sha256Hex(payload);
        Path tmp = Files.createTempDirectory("lc32-cache-");
        try {
            File dest = tmp.resolve("058-75249-062.dmg").toFile();
            Files.write(dest.toPath(), payload);
            // Unreachable port proves zero network traffic on cache hit.
            LiveExec32Runtime.downloadRamdisk("http://127.0.0.1:1/nope.ipsw",
                    "058-75249-062.dmg", wantSha, dest, "Test/1.0", null, new AtomicBoolean());

            byte[] zipBytes = buildZip("058-75249-062.dmg", payload, ZipEntry.DEFLATED);
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/bad.ipsw", ex -> {
                String range = ex.getRequestHeaders().getFirst("Range");
                if ("HEAD".equals(ex.getRequestMethod())) {
                    ex.getResponseHeaders().set("Content-Length", String.valueOf(zipBytes.length));
                    ex.sendResponseHeaders(200, -1);
                } else {
                    String[] parts = range.substring(6).split("-");
                    int start = Integer.parseInt(parts[0]);
                    int end = Math.min(zipBytes.length - 1, Integer.parseInt(parts[1]));
                    int len = end - start + 1;
                    ex.getResponseHeaders().set("Content-Range",
                            "bytes " + start + "-" + end + "/" + zipBytes.length);
                    ex.sendResponseHeaders(206, len);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write(zipBytes, start, len);
                    }
                }
                ex.close();
            });
            server.start();
            try {
                File badDest = tmp.resolve("bad.dmg").toFile();
                String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/bad.ipsw";
                boolean threw = false;
                try {
                    LiveExec32Runtime.downloadRamdisk(url, "058-75249-062.dmg",
                            "0000000000000000000000000000000000000000000000000000000000000000",
                            badDest, "Test/1.0", null, new AtomicBoolean());
                } catch (IOException expected) {
                    threw = true;
                }
                check(threw, "expected SHA-256 mismatch failure");
                check(!badDest.exists(), "bad file must not remain after failed verification");
            } finally {
                server.stop(0);
            }
        } finally {
            LiveExec32Runtime.deleteRecursively(tmp.toFile());
        }
    }
}
