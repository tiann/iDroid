// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** Host JVM, no network: javac -d build app/src/dev/idroid/panel/UpdateApk.java tests/android/UpdateApkTest.java
 *  java -cp build dev.idroid.panel.UpdateApkTest */
public final class UpdateApkTest {
    private static final String URL = "https://github.com/owner/project/releases/download/v1/test.apk";
    // SHA-256 of "abc".
    private static final String HASH = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    private static UpdateApk asset(String url, long size, String hash) {
        return UpdateApk.asset("owner/project", "v1", url, size, "sha256:" + hash);
    }

    private static HttpURLConnection response(int status, String range, String body) throws Exception {
        return new HttpURLConnection(new URL(URL)) {
            public void connect() {}
            public void disconnect() {}
            public boolean usingProxy() { return false; }
            public int getResponseCode() { return status; }
            public String getHeaderField(String key) { return "Content-Range".equals(key) ? range : null; }
            public InputStream getInputStream() throws IOException {
                return new ByteArrayInputStream(body.getBytes("UTF-8"));
            }
        };
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) throws Exception {
        UpdateApk apk = asset(URL, 3, HASH);
        check(apk != null);
        check(asset(URL.replace("https:", "http:"), 3, HASH) == null);
        check(asset(URL.replace("github.com", "github.com.invalid"), 3, HASH) == null);
        check(asset(URL.replace("v1/", "v2/"), 3, HASH) == null);
        check(asset(URL + ".sha256", 3, HASH) == null);
        check(asset(URL, 3, "../bad") == null);
        check(asset(URL, 0, HASH) == null && asset(URL, Long.MAX_VALUE, HASH) == null);

        File dir = Files.createTempDirectory("idroid-update").toFile();
        File file = new File(dir, HASH + ".apk");
        List<Integer> progress = new ArrayList<>();
        try {
            try {
                apk.transfer(response(200, null, "a"), file, progress::add);
                throw new AssertionError("short download accepted");
            } catch (IOException expected) { check(file.length() == 1); }

            try {
                apk.transfer(response(206, "bytes 0-1/3", "ab"), file, progress::add);
                throw new AssertionError("wrong range accepted");
            } catch (UpdateApk.Invalid expected) { check(file.length() == 1); }

            HttpURLConnection partial = response(206, "bytes 1-2/3", "bc");
            apk.transfer(partial, file, progress::add);
            check("bytes=1-".equals(partial.getRequestProperty("Range")));
            check(progress.get(0) == 33 && progress.get(progress.size() - 1) == 100);
            check(apk.download(dir, progress::add).equals(file));

            Files.write(file.toPath(), new byte[]{0, 1});
            apk.transfer(response(200, null, "abc"), file, progress::add);
            check(apk.verified(dir).equals(file));

            Files.write(file.toPath(), new byte[]{0, 1, 2});
            try {
                apk.download(dir, progress::add);
                throw new AssertionError("wrong digest accepted");
            } catch (UpdateApk.Invalid expected) { check(!file.exists()); }
            try {
                apk.transfer(response(200, null, "abcd"), file, progress::add);
                throw new AssertionError("oversize accepted");
            } catch (UpdateApk.Invalid expected) { check(file.length() == 0); }
            try {
                HttpURLConnection c = response(200, null, "abc");
                Thread.currentThread().interrupt();
                apk.transfer(c, file, progress::add);
                throw new AssertionError("cancel ignored");
            } catch (InterruptedIOException expected) { check(file.length() == 0); }
            finally { Thread.interrupted(); }
        } finally {
            file.delete();
            dir.delete();
        }
        System.out.println("UpdateApk OK");
    }
}
