// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** One GitHub release asset. Only the updater's private cache ever holds the download. */
final class UpdateApk {
    final String url, sha256;
    final long size;

    UpdateApk(String url, long size, String sha256) {
        this.url = url;
        this.size = size;
        this.sha256 = sha256;
    }

    // A release with no verifiable APK still has its release page.
    static UpdateApk asset(String repo, String tag, String url, long size, String digest) {
        String prefix = "https://github.com/" + repo + "/releases/download/" + tag + "/";
        if (!url.startsWith(prefix) || !url.substring(prefix.length()).matches("[A-Za-z0-9._+-]+\\.apk")
                || size <= 0 || size > 512L * 1024 * 1024 || !digest.matches("sha256:[0-9a-f]{64}"))
            return null;
        return new UpdateApk(url, size, digest.substring(7));
    }

    interface Progress { void percent(int value); }

    static final class Invalid extends IOException {}

    // Keep at most one partial download. The digest, not a tag or a redirect URL, names it:
    // publishing a different APK under the same tag must never reuse the old bytes.
    File download(File dir, Progress progress) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cache");
        File file = new File(dir, sha256 + ".apk");
        File[] entries = dir.listFiles();
        if (entries != null) for (File old : entries) if (!old.equals(file)) old.delete();
        try {
            if (file.length() < size) {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                try {
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(20000);
                    c.setRequestProperty("Accept-Encoding", "identity");
                    transfer(c, file, progress);
                } finally {
                    c.disconnect();
                }
            }
        } catch (Invalid e) {
            file.delete();
            throw e;
        }
        return verified(dir);
    }

    File verified(File dir) throws IOException {
        File file = new File(dir, sha256 + ".apk");
        if (file.length() != size || !sha256.equals(hash(file))) {
            file.delete();
            throw new Invalid();
        }
        return file;
    }

    void transfer(HttpURLConnection c, File file, Progress progress) throws IOException {
        long at = file.length();
        if (at > 0) c.setRequestProperty("Range", "bytes=" + at + "-");
        int status = c.getResponseCode();
        if (!"https".equals(c.getURL().getProtocol())) throw new Invalid();
        if (status == HttpURLConnection.HTTP_OK) {
            at = 0;  // 服务器忽略了 Range，必须从头写入，否则会把完整包拼在旧片段后面。
        } else if (status == HttpURLConnection.HTTP_PARTIAL) {
            String range = "bytes " + at + "-" + (size - 1) + "/" + size;
            if (!range.equals(c.getHeaderField("Content-Range"))) throw new Invalid();
        } else {
            if (status == 416) file.delete();
            throw new IOException("HTTP " + status);
        }
        try (InputStream in = c.getInputStream();
             FileOutputStream out = new FileOutputStream(file, at != 0)) {
            byte[] bytes = new byte[65536];
            int last = -1;
            for (int n; (n = in.read(bytes)) != -1; ) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                if (at + n > size) throw new Invalid();
                out.write(bytes, 0, n);
                at += n;
                int percent = (int) (at * 100 / size);
                if (last != percent) progress.percent(last = percent);
            }
            if (at < size) throw new IOException("short download");
        }
    }

    private static String hash(File file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
        try (InputStream in = new FileInputStream(file)) {
            byte[] bytes = new byte[65536];
            for (int n; (n = in.read(bytes)) != -1; ) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                digest.update(bytes, 0, n);
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(Integer.toHexString((b & 255) + 256).substring(1));
        return hex.toString();
    }
}
