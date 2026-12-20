// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public final class LiveExec32RuntimeTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        StringBuilder sb = new StringBuilder(64);
        for (byte b : md.digest(data)) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        Files.walk(root)
                .sorted(Comparator.reverseOrder())
                .forEach(p -> p.toFile().delete());
    }

    private static void writeFile(File f, byte[] data) throws IOException {
        f.getParentFile().mkdirs();
        Files.write(f.toPath(), data);
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("lc32-runtime-test");
        try {
            // 1. parse() accepts valid tab-separated entry and rejects http/traversal.
            byte[] payload = "liveexec32-test-payload".getBytes(StandardCharsets.UTF_8);
            String digest = sha256Hex(payload);
            String line = "com.kdt.liveexec32_0.0.1.ipa\t" + payload.length + "\t" + digest
                    + "\thttps://example.invalid/liveexec32.ipa\n";
            List<LiveExec32Runtime.Item> items = LiveExec32Runtime.parse(line);
            check(items.size() == 1, "parse returns 1 item");
            check(items.get(0).size == payload.length, "size matches");
            boolean rejectedHttp = false;
            try {
                LiveExec32Runtime.parse("rt.ipa\t1\t" + digest + "\thttp://example.invalid/rt.ipa\n");
            } catch (IOException expected) {
                rejectedHttp = true;
            }
            check(rejectedHttp, "parse rejects non-https URL");

            // 2. fetch() verifies SHA-256, caches hits, and rejects mismatches / cancellations.
            File dl = tmp.resolve("dl").toFile();
            int[] opens = {0};
            LiveExec32Runtime.Fetcher okFetcher = url -> {
                opens[0]++;
                return new ByteArrayInputStream(payload);
            };
            LiveExec32Runtime.fetch(items, dl, okFetcher, (d, t) -> {}, new AtomicBoolean());
            check(LiveExec32Runtime.downloadsReady(dl), "downloadsReady after fetch");
            check(opens[0] == 1, "fetched once");

            // Second fetch hits verified cache.
            LiveExec32Runtime.fetch(items, dl, okFetcher, (d, t) -> {}, new AtomicBoolean());
            check(opens[0] == 1, "cached file skipped re-download");

            // Corrupted payload fails without leaving ready sentinel.
            List<LiveExec32Runtime.Item> badItems = Collections.singletonList(
                    new LiveExec32Runtime.Item("bad.ipa", payload.length,
                            "0000000000000000000000000000000000000000000000000000000000000000",
                            "https://example.invalid/bad.ipa"));
            boolean badFailed = false;
            try {
                LiveExec32Runtime.fetch(badItems, dl, okFetcher, (d, t) -> {}, new AtomicBoolean());
            } catch (IOException expected) {
                badFailed = true;
            }
            check(badFailed, "fetch rejects SHA-256 mismatch");
            check(!LiveExec32Runtime.downloadsReady(dl), "ready deleted after failure");

            // Cancelled fetch aborts cleanly.
            AtomicBoolean cancel = new AtomicBoolean(true);
            boolean cancelFailed = false;
            try {
                LiveExec32Runtime.fetch(items, dl, okFetcher, (d, t) -> {}, cancel);
            } catch (IOException expected) {
                cancelFailed = true;
            }
            check(cancelFailed, "cancelled fetch throws");

            // 3. isInstalled() requires all runtime files and no pending marker.
            File root = tmp.resolve("home/root").toFile();
            check(!LiveExec32Runtime.isInstalled(root), "empty root is not installed");
            File rt = LiveExec32Runtime.runtimeDir(root);
            for (String rel : Arrays.asList(
                    "Info.plist",
                    "LiveExec32",
                    "Frameworks/LiveExec32Shared.framework/LiveExec32Shared",
                    "RootFS/usr/lib/dyld",
                    "RootFS/System/Library/Frameworks/LC32.framework/LC32")) {
                writeFile(new File(rt, rel), new byte[] {1});
            }
            check(LiveExec32Runtime.isInstalled(root), "complete runtime is installed");
            File marker = new File(root.getParentFile(), LiveExec32Runtime.INSTALLING_MARKER);
            writeFile(marker, new byte[0]);
            check(!LiveExec32Runtime.isInstalled(root), "pending marker hides incomplete install");
            marker.delete();
            check(LiveExec32Runtime.isInstalled(root), "installed again after marker removed");

            // 4. parsePrepareOutput() classifies all fwprep responses.
            LiveExec32Runtime.PrepareResult r1 = LiveExec32Runtime.parsePrepareOutput(0, "prepared\tcom.example.app\n", "");
            check(r1.status == LiveExec32Runtime.PrepareResult.Status.PREPARED
                    && "com.example.app".equals(r1.detail), "parse prepared");
            LiveExec32Runtime.PrepareResult r2 = LiveExec32Runtime.parsePrepareOutput(0, "skipped\tnative\n", "");
            check(r2.status == LiveExec32Runtime.PrepareResult.Status.SKIPPED
                    && "native".equals(r2.detail), "parse skipped");
            LiveExec32Runtime.PrepareResult r3 = LiveExec32Runtime.parsePrepareOutput(1, "error\tencrypted\n", "fwprep: encrypted");
            check(r3.status == LiveExec32Runtime.PrepareResult.Status.ENCRYPTED, "parse encrypted");
            LiveExec32Runtime.PrepareResult r4 = LiveExec32Runtime.parsePrepareOutput(1, "", "fwprep: framework collision");
            check(r4.status == LiveExec32Runtime.PrepareResult.Status.FAILED
                    && r4.detail.contains("collision"), "parse failed");

            System.out.println("LiveExec32RuntimeTest: all checks passed");
        } finally {
            deleteTree(tmp);
        }
    }
}
