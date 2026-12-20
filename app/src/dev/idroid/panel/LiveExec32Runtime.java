// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Opt-in LiveContainer/LiveExec32 runtime download, verification, unpacking, and ARM32 app
 * preparation helper. Mirrors SileoDownload/SileoBootstrap: no third-party binaries are
 * bundled in iDroid or its APK, and every download is verified by exact size and SHA-256
 * named by {@code fwprep liveexec32 list} (tools/fwprep/liveexec32.go).
 */
final class LiveExec32Runtime {
    static final String ENABLED = "liveexec32_enabled_";
    static final String RUNTIME_REL_PATH = "private/var/idroid/LiveExec32.app";
    static final String DOWNLOADS_DIR_NAME = "liveexec32-downloads";
    static final String INSTALLING_MARKER = ".liveexec32-installing";

    static final class Item {
        final String name, sha256, url;
        final long size;

        Item(String name, long size, String sha256, String url) {
            this.name = name;
            this.size = size;
            this.sha256 = sha256;
            this.url = url;
        }
    }

    static final class PrepareResult {
        enum Status { PREPARED, SKIPPED, ENCRYPTED, FAILED }

        final Status status;
        final String detail;

        PrepareResult(Status status, String detail) {
            this.status = status;
            this.detail = detail == null ? "" : detail;
        }
    }

    interface Progress {
        void at(long done, long total);
    }

    interface Fetcher {
        InputStream open(String url) throws IOException;
    }

    private LiveExec32Runtime() { }

    static File runtimeDir(File root) {
        return new File(root, RUNTIME_REL_PATH);
    }

    static File downloadsDir(File home) {
        return new File(home, DOWNLOADS_DIR_NAME);
    }

    private static File installingMarker(File root) {
        return new File(root.getParentFile(), INSTALLING_MARKER);
    }

    static boolean downloadsReady(File dir) {
        return new File(dir, "ready").isFile();
    }

    static boolean isInstalled(File root) {
        if (Files.exists(installingMarker(root).toPath(), LinkOption.NOFOLLOW_LINKS)) return false;
        File rt = runtimeDir(root);
        return new File(rt, "Info.plist").isFile()
                && new File(rt, "LiveExec32").isFile()
                && new File(rt, "Frameworks/LiveExec32Shared.framework/LiveExec32Shared").isFile()
                && new File(rt, "RootFS/usr/lib/dyld").isFile()
                && new File(rt, "RootFS/System/Library/Frameworks/LC32.framework/LC32").isFile();
    }

    static boolean isAvailable(File home) {
        return isInstalled(new File(home, "root")) || downloadsReady(downloadsDir(home));
    }

    static void reject(File dir) {
        new File(dir, "ready").delete();
    }

    static void clear(File dir) {
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) f.delete();
        dir.delete();
    }

    static List<Item> parse(String listing) throws IOException {
        List<Item> items = new ArrayList<>();
        for (String line : listing.split("\n")) {
            if (line.isEmpty()) continue;
            String[] f = line.split("\t");
            try {
                if (f.length != 4 || f[0].isEmpty() || f[0].contains("/") || f[0].startsWith(".")
                        || f[2].length() != 64 || !f[2].matches("[0-9a-fA-F]{64}")
                        || !f[3].startsWith("https://")) {
                    throw new IOException("unexpected line from fwprep: " + line);
                }
                long size = Long.parseLong(f[1]);
                if (size < 0) throw new IOException("unexpected line from fwprep: " + line);
                items.add(new Item(f[0], size, f[2], f[3]));
            } catch (NumberFormatException e) {
                throw new IOException("unexpected line from fwprep: " + line);
            }
        }
        if (items.isEmpty()) throw new IOException("fwprep names no LiveExec32 files");
        return items;
    }

    static List<Item> items(File fwprep) throws IOException {
        Process p = new ProcessBuilder(fwprep.getPath(), "liveexec32", "list").start();
        try (InputStream in = p.getInputStream()) {
            return parse(readAllUtf8(in));
        } finally {
            p.destroy();
        }
    }

    static Fetcher https(String userAgent) {
        return url -> {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", userAgent);
            int code = c.getResponseCode();
            if (code != 200) {
                c.disconnect();
                throw new IOException(new URL(url).getHost() + " answered " + code);
            }
            return new FilterInputStream(c.getInputStream()) {
                @Override public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        c.disconnect();
                    }
                }
            };
        };
    }

    static void fetch(List<Item> items, File dir, Fetcher fetcher, Progress progress, AtomicBoolean cancelled)
            throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        File ready = new File(dir, "ready");
        Files.deleteIfExists(ready.toPath());
        long total = 0, done = 0;
        for (Item item : items) total += item.size;
        byte[] buf = new byte[65536];
        for (Item item : items) {
            File file = new File(dir, item.name);
            if (file.isFile() && file.length() == item.size) {
                try (InputStream in = Files.newInputStream(file.toPath())) {
                    if (item.sha256.equalsIgnoreCase(sha256(in, null, item.size, buf, cancelled, null, 0, 0))) {
                        done += item.size;
                        progress.at(done, total);
                        continue;
                    }
                }
            }
            File part = new File(dir, item.name + ".part");
            try (InputStream in = fetcher.open(item.url); OutputStream out = new FileOutputStream(part)) {
                String got = sha256(in, out, item.size, buf, cancelled, progress, done, total);
                if (!item.sha256.equalsIgnoreCase(got)) {
                    throw new IOException(item.name + " is not the expected file (SHA-256 differs)");
                }
            } catch (IOException e) {
                part.delete();
                throw e;
            }
            Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            done += item.size;
        }
        if (!ready.createNewFile()) throw new IOException("cannot create " + ready);
    }

    static void unpack(File fwprep, File downloadsDir, File root) throws IOException {
        if (!downloadsReady(downloadsDir)) throw new IOException("LiveExec32 download is not ready");
        File marker = installingMarker(root);
        File dest = runtimeDir(root);
        File parent = marker.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("cannot create " + parent);
        }
        if (!marker.isFile()) marker.createNewFile();
        Process p = new ProcessBuilder(fwprep.getPath(), "liveexec32", "unpack",
                downloadsDir.getPath(), dest.getPath()).redirectErrorStream(true).start();
        String out;
        try (InputStream in = p.getInputStream()) {
            out = readAllUtf8(in).trim();
        }
        int code;
        try {
            code = p.waitFor();
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("cancelled");
        }
        if (code != 0) {
            throw new IOException(out.isEmpty() ? "fwprep liveexec32 unpack failed" : out);
        }
        Files.deleteIfExists(marker.toPath());
        if (!isInstalled(root)) {
            throw new IOException("LiveExec32 runtime incomplete after unpack");
        }
        clear(downloadsDir);
    }

    static PrepareResult parsePrepareOutput(int exitCode, String stdout, String stderr) {
        String out = stdout == null ? "" : stdout.trim();
        String err = stderr == null ? "" : stderr.trim();
        for (String line : out.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("prepared\t")) {
                return new PrepareResult(PrepareResult.Status.PREPARED, trimmed.substring(9));
            }
            if (trimmed.startsWith("skipped\t")) {
                return new PrepareResult(PrepareResult.Status.SKIPPED, trimmed.substring(8));
            }
            if (trimmed.equals("error\tencrypted")) {
                return new PrepareResult(PrepareResult.Status.ENCRYPTED, "");
            }
        }
        if (exitCode == 0) {
            return new PrepareResult(PrepareResult.Status.SKIPPED, out);
        }
        String detail = !err.isEmpty() ? err : (!out.isEmpty() ? out : "exit " + exitCode);
        return new PrepareResult(PrepareResult.Status.FAILED, detail);
    }

    static PrepareResult prepareApp(File fwprep, File root, File appDir) throws IOException {
        Process p = new ProcessBuilder(fwprep.getPath(), "liveexec32", "prepare",
                "-runtime", runtimeDir(root).getPath(),
                "-app", appDir.getPath()).start();
        String stdout;
        String stderr;
        try (InputStream in = p.getInputStream(); InputStream err = p.getErrorStream()) {
            stdout = readAllUtf8(in);
            stderr = readAllUtf8(err);
        }
        int code;
        try {
            code = p.waitFor();
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("cancelled");
        }
        return parsePrepareOutput(code, stdout, stderr);
    }

    private static String sha256(InputStream in, OutputStream out, long size, byte[] buf,
            AtomicBoolean cancelled, Progress progress, long before, long total) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        long got = 0;
        for (int n; (n = in.read(buf)) != -1; ) {
            if (cancelled.get()) throw new InterruptedIOException("cancelled");
            got += n;
            if (got > size) throw new IOException("more data than expected");
            digest.update(buf, 0, n);
            if (out != null) out.write(buf, 0, n);
            if (progress != null) progress.at(before + got, total);
        }
        if (got != size) throw new IOException("less data than expected");
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest.digest()) hex.append(String.format("%02x", b & 0xff));
        return hex.toString();
    }

    private static String readAllUtf8(InputStream in) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
        return new String(all.toByteArray(), StandardCharsets.UTF_8);
    }
}
