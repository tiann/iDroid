// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Opt-in LiveExec32 runtime helper. The open-source LiveExec32 runtime is built from
 * pinned upstream sources plus {@code liveexec32/patches/} and bundled in iDroid's APK
 * under {@code assets/liveexec32/} (zero GitHub download at runtime). Because iDroid
 * never ships Apple binaries, only Apple's unmodified ~24 MB iOS 10.3.3 32-bit restore
 * ramdisk ({@code 058-75249-062.dmg}) is fetched on-device via partial-ZIP HTTP Range
 * requests directly from Apple's servers and combined by {@code fwprep liveexec32 assemble}.
 *
 * <p>Kept pure JDK (no {@code android.*} imports) so host unit tests compile directly.
 */
final class LiveExec32Runtime {
    static final String ENABLED = "liveexec32_enabled_";
    static final String RUNTIME_REL_PATH = "private/var/idroid/LiveExec32.app";
    static final String DOWNLOADS_DIR_NAME = "liveexec32-downloads";
    static final String BUNDLE_STAGE_DIR_NAME = "liveexec32-bundle";
    static final String INSTALLING_MARKER = ".liveexec32-installing";
    static final String BUNDLE_STAMP_NAME = ".idroid-bundle-stamp";

    private static final int MAX_HTTP_ATTEMPTS = 3;
    private static final int MAX_HTTP_REDIRECTS = 5;
    private static final Pattern MCM_IDENTIFIER =
            Pattern.compile("<key>MCMMetadataIdentifier</key>\\s*<string>([^<]+)</string>");

    static final String RAMDISK_IPSW_URL =
            "https://secure-appldnld.apple.com/ios10.3.3/091-23384-20170719-CA966D80-6977-11E7-9F96-3E9100BA0AE3/iPhone_4.0_32bit_10.3.3_14G60_Restore.ipsw";
    static final String RAMDISK_MEMBER = "058-75249-062.dmg";
    static final String RAMDISK_SHA256 =
            "d50dff8eae1a17cc91369929fdea4dc0cdf815c6b8e11f5809cc16629f3f1a44";

    static final class LogEntry {
        final String appLabel;
        final File file;
        final long lastModified;
        final long size;

        LogEntry(String appLabel, File file, long lastModified, long size) {
            this.appLabel = appLabel;
            this.file = file;
            this.lastModified = lastModified;
            this.size = size;
        }
    }

    static final class RamdiskInfo {
        final String member, sha256, payloadSha256, url;

        RamdiskInfo(String member, String sha256, String payloadSha256, String url) {
            this.member = member;
            this.sha256 = sha256;
            this.payloadSha256 = payloadSha256;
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

    private LiveExec32Runtime() { }

    static File runtimeDir(File root) {
        return new File(root, RUNTIME_REL_PATH);
    }

    static File downloadsDir(File home) {
        return new File(home, DOWNLOADS_DIR_NAME);
    }

    static File ramdiskFile(File home) {
        return new File(new File(home, "firmware"), RAMDISK_MEMBER);
    }

    static File bundleStageDir(File home) {
        return new File(home, BUNDLE_STAGE_DIR_NAME);
    }

    private static File installingMarker(File root) {
        return new File(root.getParentFile(), INSTALLING_MARKER);
    }

    static boolean ramdiskReady(File home) {
        File dmg = ramdiskFile(home);
        if (!dmg.isFile()) return false;
        try {
            return RAMDISK_SHA256.equalsIgnoreCase(sha256File(dmg));
        } catch (IOException e) {
            return false;
        }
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
        return isInstalled(new File(home, "root"));
    }

    static String computeBundleStamp(File manifestFile) throws IOException {
        return sha256File(manifestFile);
    }

    static String computeBundleStamp(InputStream in) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        byte[] buf = new byte[16384];
        for (int n; (n = in.read(buf)) != -1; ) {
            digest.update(buf, 0, n);
        }
        return toHex(digest.digest());
    }

    static void writeBundleStamp(File root, String stamp) throws IOException {
        if (stamp == null || stamp.trim().isEmpty()) return;
        File rt = runtimeDir(root);
        if (!rt.isDirectory() && !rt.mkdirs()) {
            throw new IOException("cannot create " + rt);
        }
        File target = new File(rt, BUNDLE_STAMP_NAME);
        File tmp = new File(rt, BUNDLE_STAMP_NAME + ".tmp");
        try {
            Files.write(tmp.toPath(), (stamp.trim() + "\n").getBytes(StandardCharsets.UTF_8));
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            tmp.delete();
            throw e;
        }
    }

    static boolean needsUpgrade(File root, String expectedStamp) {
        if (expectedStamp == null || expectedStamp.trim().isEmpty()) return false;
        File stampFile = new File(runtimeDir(root), BUNDLE_STAMP_NAME);
        if (!stampFile.isFile()) return true;
        try {
            String actual = new String(Files.readAllBytes(stampFile.toPath()), StandardCharsets.UTF_8).trim();
            return !expectedStamp.trim().equalsIgnoreCase(actual);
        } catch (IOException e) {
            return true;
        }
    }

    static List<LogEntry> listRecentLogs(File root, int maxCount) {
        List<LogEntry> found = new ArrayList<>();
        if (root == null || maxCount <= 0) return found;
        File containers = new File(root, "private/var/mobile/Containers/Data/Application");
        File[] dirs = containers.listFiles(File::isDirectory);
        if (dirs == null) return found;
        for (File dir : dirs) {
            File docs = new File(dir, "Documents");
            if (!docs.isDirectory()) continue;
            String label = null;
            for (String name : new String[] { "LiveExec32.log", "LiveExec32.old.log" }) {
                File log = new File(docs, name);
                if (!log.isFile()) continue;
                if (label == null) label = resolveContainerLabel(dir);
                found.add(new LogEntry(label, log, log.lastModified(), log.length()));
            }
        }
        found.sort((a, b) -> {
            int cmp = Long.compare(b.lastModified, a.lastModified);
            return cmp != 0 ? cmp : a.file.getPath().compareTo(b.file.getPath());
        });
        if (found.size() > maxCount) {
            return new ArrayList<>(found.subList(0, maxCount));
        }
        return found;
    }

    private static String resolveContainerLabel(File containerDir) {
        File meta = new File(containerDir, ".com.apple.mobile_container_manager.metadata.plist");
        if (meta.isFile() && meta.length() > 0 && meta.length() <= 65536L) {
            try {
                byte[] bytes = Files.readAllBytes(meta.toPath());
                if (bytes.length >= 6 && bytes[0] == 'b' && bytes[1] == 'p' && bytes[2] == 'l'
                        && bytes[3] == 'i' && bytes[4] == 's' && bytes[5] == 't') {
                    String id = readBplistIdentifier(bytes);
                    return id != null ? id : containerDir.getName();
                }
                String xml = new String(bytes, StandardCharsets.UTF_8);
                Matcher m = MCM_IDENTIFIER.matcher(xml);
                if (m.find()) {
                    String id = m.group(1).trim();
                    if (!id.isEmpty()) return id;
                }
            } catch (IOException ignored) {
                // Fall back to container directory name.
            }
        }
        return containerDir.getName();
    }

    private static String readBplistIdentifier(byte[] data) {
        if (data == null || data.length < 40) return null;
        if (data[0] != 'b' || data[1] != 'p' || data[2] != 'l' || data[3] != 'i'
                || data[4] != 's' || data[5] != 't' || data[6] != '0' || data[7] != '0') {
            return null;
        }
        int trailer = data.length - 32;
        int offsetIntSize = data[trailer + 6] & 0xff;
        int objectRefSize = data[trailer + 7] & 0xff;
        if (!isValidOffsetSize(offsetIntSize) || !isValidObjectRefSize(objectRefSize)) {
            return null;
        }
        long numObjects = readBigEndianUnsigned(data, trailer + 8, 8);
        long topObject = readBigEndianUnsigned(data, trailer + 16, 8);
        long offsetTableOff = readBigEndianUnsigned(data, trailer + 24, 8);
        if (numObjects <= 0 || topObject < 0 || topObject >= numObjects
                || offsetTableOff < 8 || offsetTableOff > trailer) {
            return null;
        }
        int offsetTableStart = (int) offsetTableOff;
        if (numObjects > (trailer - offsetTableStart) / offsetIntSize) {
            return null;
        }
        int topOff = readBplistObjectOffset(data, offsetTableStart, offsetIntSize, numObjects, topObject);
        if (topOff < 0 || (data[topOff] & 0xf0) != 0xd0) return null;
        int[] nextPos = new int[1];
        long entryCountLong = readBplistLength(data, topOff, offsetTableStart, nextPos);
        if (entryCountLong < 0) return null;
        int refsStart = nextPos[0];
        if (entryCountLong > (offsetTableStart - refsStart) / (2L * objectRefSize)) {
            return null;
        }
        int entryCount = (int) entryCountLong;
        int valsStart = refsStart + entryCount * objectRefSize;
        for (int i = 0; i < entryCount; i++) {
            long keyIdx = readBigEndianUnsigned(data, refsStart + i * objectRefSize, objectRefSize);
            int keyOff = readBplistObjectOffset(data, offsetTableStart, offsetIntSize, numObjects, keyIdx);
            if (keyOff < 0) return null;
            String key = readBplistString(data, keyOff, offsetTableStart);
            if ("MCMMetadataIdentifier".equals(key)) {
                long valIdx = readBigEndianUnsigned(data, valsStart + i * objectRefSize, objectRefSize);
                int valOff = readBplistObjectOffset(data, offsetTableStart, offsetIntSize, numObjects, valIdx);
                if (valOff < 0) return null;
                String val = readBplistString(data, valOff, offsetTableStart);
                if (val == null) return null;
                String id = val.trim();
                return id.isEmpty() ? null : id;
            }
        }
        return null;
    }

    private static boolean isValidOffsetSize(int size) {
        return size == 1 || size == 2 || size == 4 || size == 8;
    }

    private static boolean isValidObjectRefSize(int size) {
        return size == 1 || size == 2 || size == 4;
    }

    private static int readBplistObjectOffset(byte[] data, int offsetTableStart,
            int offsetIntSize, long numObjects, long index) {
        if (index < 0 || index >= numObjects) return -1;
        int pos = offsetTableStart + (int) (index * offsetIntSize);
        long off = readBigEndianUnsigned(data, pos, offsetIntSize);
        if (off < 8 || off >= offsetTableStart) return -1;
        return (int) off;
    }

    private static long readBigEndianUnsigned(byte[] data, int offset, int size) {
        if (offset < 0 || size <= 0 || size > 8 || offset > data.length - size) {
            return -1L;
        }
        long value = 0;
        for (int i = 0; i < size; i++) {
            value = (value << 8) | (data[offset + i] & 0xffL);
        }
        return value < 0 ? -1L : value;
    }

    private static long readBplistLength(byte[] data, int off, int limit, int[] outNextPos) {
        if (off < 8 || off >= limit) return -1L;
        int count = data[off] & 0x0f;
        int next = off + 1;
        if (count == 0x0f) {
            if (next >= limit) return -1L;
            int intMarker = data[next] & 0xff;
            if ((intMarker & 0xf0) != 0x10) return -1L;
            int exp = intMarker & 0x0f;
            if (exp > 3) return -1L;
            int intSize = 1 << exp;
            if (intSize > limit - (next + 1)) return -1L;
            long extended = readBigEndianUnsigned(data, next + 1, intSize);
            if (extended < 0) return -1L;
            outNextPos[0] = next + 1 + intSize;
            return extended;
        }
        outNextPos[0] = next;
        return count;
    }

    private static String readBplistString(byte[] data, int off, int limit) {
        if (off < 8 || off >= limit) return null;
        int type = data[off] & 0xf0;
        if (type != 0x50 && type != 0x60) return null;
        int[] nextPos = new int[1];
        long countLong = readBplistLength(data, off, limit, nextPos);
        if (countLong < 0) return null;
        int payloadPos = nextPos[0];
        if (type == 0x50) {
            if (countLong > limit - payloadPos) return null;
            return new String(data, payloadPos, (int) countLong, StandardCharsets.US_ASCII);
        }
        if (countLong > (limit - payloadPos) / 2) return null;
        return new String(data, payloadPos, (int) (countLong * 2), StandardCharsets.UTF_16BE);
    }

    static String readLogTail(File file, int maxBytes) throws IOException {
        if (file == null || !file.isFile() || maxBytes <= 0) return "";
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long len = raf.length();
            long start = Math.max(0L, len - maxBytes);
            int toRead = (int) (len - start);
            byte[] buf = new byte[toRead];
            raf.seek(start);
            raf.readFully(buf);
            int offset = 0;
            if (start > 0) {
                while (offset < buf.length && offset < 3 && (buf[offset] & 0xc0) == 0x80) {
                    offset++;
                }
            }
            return new String(buf, offset, buf.length - offset, StandardCharsets.UTF_8);
        }
    }

    static void deleteRecursively(File f) {
        if (f == null || !Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
        if (f.isDirectory() && !Files.isSymbolicLink(f.toPath())) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursively(child);
            }
        }
        f.delete();
    }

    static RamdiskInfo parseRamdiskInfo(String line) throws IOException {
        String trimmed = line == null ? "" : line.trim();
        String[] f = trimmed.split("\t");
        if (f.length != 4 || f[0].isEmpty() || !f[1].matches("[0-9a-fA-F]{64}")
                || !f[2].matches("[0-9a-fA-F]{64}")
                || (!f[3].startsWith("http://") && !f[3].startsWith("https://"))) {
            throw new IOException("unexpected ramdisk-info from fwprep: " + trimmed);
        }
        return new RamdiskInfo(f[0], f[1], f[2], f[3]);
    }

    static RamdiskInfo ramdiskInfo(File fwprep) throws IOException {
        Process p = new ProcessBuilder(fwprep.getPath(), "liveexec32", "ramdisk-info").start();
        try (InputStream in = p.getInputStream()) {
            return parseRamdiskInfo(readAllUtf8(in));
        } finally {
            p.destroy();
        }
    }

    /**
     * Fetches a single member from a remote ZIP archive using HTTP Range requests,
     * verifies its CRC-32 and SHA-256, and atomically writes it to {@code dest}.
     * Reuses {@code dest} immediately with zero network requests if it already matches.
     */
    static void downloadRamdisk(String ipswUrl, String memberName, String expectedSha256,
            File dest, String userAgent, Progress progress, AtomicBoolean cancelled)
            throws IOException {
        if (dest.isFile() && expectedSha256.equalsIgnoreCase(sha256File(dest))) {
            long len = dest.length();
            if (progress != null) progress.at(len, len);
            return;
        }
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("cannot create " + parent);
        }

        long archiveSize = probeContentLength(ipswUrl, userAgent, cancelled);
        if (archiveSize < 22) throw new IOException("invalid remote IPSW size: " + archiveSize);

        long tailLen = Math.min(archiveSize, 65557L);
        long tailStart = archiveSize - tailLen;
        byte[] tail = fetchRange(ipswUrl, tailStart, archiveSize - 1, userAgent, cancelled, null, 0, 0);
        int eocd = findEocd(tail);
        if (eocd < 0) throw new IOException("missing ZIP end-of-central-directory");

        ByteBuffer tb = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN);
        long cdSize = tb.getInt(eocd + 12) & 0xffffffffL;
        long cdOffset = tb.getInt(eocd + 16) & 0xffffffffL;
        if (cdOffset == 0xffffffffL || cdSize == 0xffffffffL) {
            int locPos = eocd - 20;
            if (locPos < 0 || tb.getInt(locPos) != 0x07064b50) {
                throw new IOException("missing ZIP64 end-of-central-directory locator");
            }
            long z64Off = tb.getLong(locPos + 8);
            byte[] z64 = fetchRange(ipswUrl, z64Off, z64Off + 55, userAgent, cancelled, null, 0, 0);
            ByteBuffer zb = ByteBuffer.wrap(z64).order(ByteOrder.LITTLE_ENDIAN);
            if (zb.getInt(0) != 0x06064b50) throw new IOException("invalid ZIP64 EOCD signature");
            cdSize = zb.getLong(40);
            cdOffset = zb.getLong(48);
        }
        if (cdSize <= 0 || cdSize > (64L << 20) || cdOffset + cdSize > archiveSize) {
            throw new IOException("invalid ZIP central directory bounds");
        }

        byte[] cd = fetchRange(ipswUrl, cdOffset, cdOffset + cdSize - 1, userAgent, cancelled, null, 0, 0);
        ZipEntryMeta meta = findCentralEntry(cd, memberName);
        if (meta == null) throw new IOException(memberName + " not found in remote IPSW");
        if (meta.method != 0 && meta.method != 8) {
            throw new IOException("unsupported ZIP compression method " + meta.method);
        }

        byte[] lfh = fetchRange(ipswUrl, meta.localHeaderOffset,
                Math.min(archiveSize - 1, meta.localHeaderOffset + 29), userAgent, cancelled, null, 0, 0);
        ByteBuffer lb = ByteBuffer.wrap(lfh).order(ByteOrder.LITTLE_ENDIAN);
        if (lfh.length < 30 || lb.getInt(0) != 0x04034b50) {
            throw new IOException("invalid ZIP local file header");
        }
        int lfhNameLen = lb.getShort(26) & 0xffff;
        int lfhExtraLen = lb.getShort(28) & 0xffff;
        long dataStart = meta.localHeaderOffset + 30L + lfhNameLen + lfhExtraLen;
        long dataEnd = dataStart + meta.compressedSize - 1;
        if (meta.compressedSize <= 0 || dataEnd >= archiveSize) {
            throw new IOException("invalid compressed member range");
        }

        File part = new File(dest.getPath() + ".part");
        File comp = new File(dest.getPath() + ".zipdata");
        try {
            downloadRangeToFile(ipswUrl, dataStart, dataEnd, meta.compressedSize, comp,
                    userAgent, cancelled, progress);
            inflateAndVerify(comp, part, meta, expectedSha256, cancelled);
            Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            part.delete();
            throw e;
        } finally {
            comp.delete();
        }
    }

    private static final class ZipEntryMeta {
        final int method;
        final long crc32;
        final long compressedSize;
        final long uncompressedSize;
        final long localHeaderOffset;

        ZipEntryMeta(int method, long crc32, long compressedSize,
                long uncompressedSize, long localHeaderOffset) {
            this.method = method;
            this.crc32 = crc32;
            this.compressedSize = compressedSize;
            this.uncompressedSize = uncompressedSize;
            this.localHeaderOffset = localHeaderOffset;
        }
    }

    private static int findEocd(byte[] tail) {
        for (int i = tail.length - 22; i >= 0; i--) {
            if (tail[i] == 0x50 && tail[i + 1] == 0x4b
                    && tail[i + 2] == 0x05 && tail[i + 3] == 0x06) {
                int commentLen = (tail[i + 20] & 0xff) | ((tail[i + 21] & 0xff) << 8);
                if (i + 22 + commentLen == tail.length) return i;
            }
        }
        return -1;
    }

    private static ZipEntryMeta findCentralEntry(byte[] cd, String target) {
        ByteBuffer b = ByteBuffer.wrap(cd).order(ByteOrder.LITTLE_ENDIAN);
        int pos = 0;
        while (pos + 46 <= cd.length) {
            if (b.getInt(pos) != 0x02014b50) break;
            int method = b.getShort(pos + 10) & 0xffff;
            long crc = b.getInt(pos + 16) & 0xffffffffL;
            long comp = b.getInt(pos + 20) & 0xffffffffL;
            long uncomp = b.getInt(pos + 24) & 0xffffffffL;
            int nameLen = b.getShort(pos + 28) & 0xffff;
            int extraLen = b.getShort(pos + 30) & 0xffff;
            int commentLen = b.getShort(pos + 32) & 0xffff;
            long lfhOff = b.getInt(pos + 42) & 0xffffffffL;
            if (pos + 46 + nameLen + extraLen + commentLen > cd.length) break;
            String name = new String(cd, pos + 46, nameLen, StandardCharsets.UTF_8);
            if (name.equals(target)) {
                int exPos = pos + 46 + nameLen;
                int exEnd = exPos + extraLen;
                while (exPos + 4 <= exEnd) {
                    int id = b.getShort(exPos) & 0xffff;
                    int sz = b.getShort(exPos + 2) & 0xffff;
                    int dp = exPos + 4;
                    if (dp + sz > exEnd) break;
                    if (id == 0x0001) {
                        if (uncomp == 0xffffffffL && dp + 8 <= dp + sz) {
                            uncomp = b.getLong(dp);
                            dp += 8;
                        }
                        if (comp == 0xffffffffL && dp + 8 <= exPos + 4 + sz) {
                            comp = b.getLong(dp);
                            dp += 8;
                        }
                        if (lfhOff == 0xffffffffL && dp + 8 <= exPos + 4 + sz) {
                            lfhOff = b.getLong(dp);
                        }
                    }
                    exPos += 4 + sz;
                }
                return new ZipEntryMeta(method, crc, comp, uncomp, lfhOff);
            }
            pos += 46 + nameLen + extraLen + commentLen;
        }
        return null;
    }

    private static boolean isRedirect(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    private static HttpURLConnection openWithRedirects(String url, String method, String userAgent,
            String rangeHeader, AtomicBoolean cancelled) throws IOException {
        String current = url;
        String currentMethod = method;
        for (int hop = 0; hop <= MAX_HTTP_REDIRECTS; hop++) {
            if (cancelled != null && cancelled.get()) throw new InterruptedIOException("cancelled");
            URI parsedUri;
            URL parsed;
            try {
                parsedUri = new URI(current);
                parsed = parsedUri.toURL();
            } catch (URISyntaxException | IllegalArgumentException e) {
                throw new IOException("invalid HTTP URL: " + current, e);
            }
            String protocol = parsed.getProtocol();
            if (!"http".equalsIgnoreCase(protocol) && !"https".equalsIgnoreCase(protocol)) {
                throw new IOException("unsupported redirect scheme: " + protocol);
            }
            HttpURLConnection c = (HttpURLConnection) parsed.openConnection();
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod(currentMethod);
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", userAgent);
            if (rangeHeader != null) {
                c.setRequestProperty("Range", rangeHeader);
            }
            int code;
            try {
                code = c.getResponseCode();
            } catch (IOException e) {
                c.disconnect();
                throw e;
            }
            if (isRedirect(code)) {
                String location = c.getHeaderField("Location");
                c.disconnect();
                if (location == null || location.trim().isEmpty()) {
                    throw new IOException("HTTP " + code + " redirect without Location header");
                }
                if (hop == MAX_HTTP_REDIRECTS) {
                    throw new IOException("too many HTTP redirects (" + MAX_HTTP_REDIRECTS + ")");
                }
                try {
                    current = parsedUri.resolve(location.trim()).toURL().toString();
                } catch (IllegalArgumentException e) {
                    throw new IOException("invalid redirect URL: " + location, e);
                }
                if (code == 303 && !"GET".equals(currentMethod) && !"HEAD".equals(currentMethod)) {
                    currentMethod = "GET";
                }
                continue;
            }
            return c;
        }
        throw new IOException("too many HTTP redirects (" + MAX_HTTP_REDIRECTS + ")");
    }

    private static void sleepBackoff(int attempt, AtomicBoolean cancelled) throws InterruptedIOException {
        if (cancelled != null && cancelled.get()) throw new InterruptedIOException("cancelled");
        long delayMs = 1000L << (attempt - 1); // 1s after attempt 1, 2s after attempt 2
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("cancelled");
        }
    }

    private static long probeContentLength(String url, String userAgent, AtomicBoolean cancelled) throws IOException {
        IOException lastError = null;
        for (int attempt = 1; attempt <= MAX_HTTP_ATTEMPTS; attempt++) {
            HttpURLConnection c = null;
            try {
                c = openWithRedirects(url, "HEAD", userAgent, null, cancelled);
                int code = c.getResponseCode();
                if (code == 200 || code == 206) {
                    long len = c.getContentLengthLong();
                    if (len > 0) return len;
                }
                break;
            } catch (InterruptedIOException e) {
                throw e;
            } catch (IOException e) {
                lastError = e;
                if (attempt < MAX_HTTP_ATTEMPTS) sleepBackoff(attempt, cancelled);
            } finally {
                if (c != null) c.disconnect();
            }
        }
        // Fallback: GET bytes=0-0 and parse Content-Range total size.
        for (int attempt = 1; attempt <= MAX_HTTP_ATTEMPTS; attempt++) {
            HttpURLConnection r = null;
            try {
                r = openWithRedirects(url, "GET", userAgent, "bytes=0-0", cancelled);
                int code = r.getResponseCode();
                String cr = r.getHeaderField("Content-Range");
                if (code == 206 && cr != null) {
                    int slash = cr.lastIndexOf('/');
                    if (slash > 0) return Long.parseLong(cr.substring(slash + 1).trim());
                }
                throw new IOException("server did not report Content-Range (HTTP " + code + ")");
            } catch (InterruptedIOException e) {
                throw e;
            } catch (NumberFormatException e) {
                throw new IOException("invalid Content-Range header", e);
            } catch (IOException e) {
                lastError = e;
                if (attempt < MAX_HTTP_ATTEMPTS) sleepBackoff(attempt, cancelled);
            } finally {
                if (r != null) r.disconnect();
            }
        }
        throw lastError != null ? lastError : new IOException("unable to probe remote IPSW size");
    }

    private static byte[] fetchRange(String url, long start, long end, String userAgent,
            AtomicBoolean cancelled, Progress progress, long before, long total) throws IOException {
        String range = "bytes=" + start + "-" + end;
        IOException lastError = null;
        for (int attempt = 1; attempt <= MAX_HTTP_ATTEMPTS; attempt++) {
            HttpURLConnection c = null;
            try {
                c = openWithRedirects(url, "GET", userAgent, range, cancelled);
                int code = c.getResponseCode();
                if (code != 206 && !(code == 200 && start == 0)) {
                    throw new IOException(c.getURL().getHost() + " answered " + code);
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(end - start + 1, 1 << 20));
                byte[] buf = new byte[16384];
                long want = end - start + 1;
                long got = 0;
                try (InputStream in = c.getInputStream()) {
                    while (got < want) {
                        if (cancelled != null && cancelled.get()) throw new InterruptedIOException("cancelled");
                        int toRead = (int) Math.min(buf.length, want - got);
                        int n = in.read(buf, 0, toRead);
                        if (n < 0) break;
                        out.write(buf, 0, n);
                        got += n;
                        if (progress != null) progress.at(before + got, total);
                    }
                }
                if (got != want) throw new IOException("short HTTP range read: " + got + " of " + want);
                return out.toByteArray();
            } catch (InterruptedIOException e) {
                throw e;
            } catch (IOException e) {
                lastError = e;
                if (attempt < MAX_HTTP_ATTEMPTS) sleepBackoff(attempt, cancelled);
            } finally {
                if (c != null) c.disconnect();
            }
        }
        throw lastError != null ? lastError : new IOException("HTTP range fetch failed");
    }

    private static void downloadRangeToFile(String url, long start, long end, long want, File outFile,
            String userAgent, AtomicBoolean cancelled, Progress progress) throws IOException {
        String range = "bytes=" + start + "-" + end;
        IOException lastError = null;
        for (int attempt = 1; attempt <= MAX_HTTP_ATTEMPTS; attempt++) {
            HttpURLConnection c = null;
            try {
                c = openWithRedirects(url, "GET", userAgent, range, cancelled);
                int code = c.getResponseCode();
                if (code != 206) {
                    throw new IOException(c.getURL().getHost() + " answered " + code + " for range request");
                }
                byte[] buf = new byte[65536];
                long got = 0;
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(outFile)) {
                    while (got < want) {
                        if (cancelled != null && cancelled.get()) throw new InterruptedIOException("cancelled");
                        int toRead = (int) Math.min(buf.length, want - got);
                        int n = in.read(buf, 0, toRead);
                        if (n < 0) break;
                        out.write(buf, 0, n);
                        got += n;
                        if (progress != null) progress.at(got, want);
                    }
                }
                if (got != want) throw new IOException("short ramdisk download: " + got + " of " + want);
                return;
            } catch (InterruptedIOException e) {
                throw e;
            } catch (IOException e) {
                lastError = e;
                if (attempt < MAX_HTTP_ATTEMPTS) sleepBackoff(attempt, cancelled);
            } finally {
                if (c != null) c.disconnect();
            }
        }
        throw lastError != null ? lastError : new IOException("ramdisk download failed");
    }

    private static void inflateAndVerify(File compFile, File destFile, ZipEntryMeta meta,
            String expectedSha256, AtomicBoolean cancelled) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        CRC32 crc = new CRC32();
        Inflater inflater = meta.method == 8 ? new Inflater(true) : null;
        try (InputStream raw = Files.newInputStream(compFile.toPath());
             InputStream in = inflater != null ? new InflaterInputStream(raw, inflater, 65536) : raw;
             OutputStream out = new FileOutputStream(destFile)) {
            byte[] buf = new byte[65536];
            long written = 0;
            for (int n; (n = in.read(buf)) != -1; ) {
                if (cancelled != null && cancelled.get()) throw new InterruptedIOException("cancelled");
                written += n;
                if (meta.uncompressedSize > 0 && written > meta.uncompressedSize) {
                    throw new IOException("decompressed ramdisk exceeds declared ZIP size");
                }
                crc.update(buf, 0, n);
                digest.update(buf, 0, n);
                out.write(buf, 0, n);
            }
            if (meta.uncompressedSize > 0 && written != meta.uncompressedSize) {
                throw new IOException("decompressed ramdisk size mismatch");
            }
        } finally {
            if (inflater != null) inflater.end();
        }
        if (crc.getValue() != meta.crc32) {
            throw new IOException("ramdisk CRC-32 mismatch");
        }
        String gotSha = toHex(digest.digest());
        if (!expectedSha256.equalsIgnoreCase(gotSha)) {
            throw new IOException("ramdisk SHA-256 mismatch: got " + gotSha);
        }
    }

    static void assemble(File fwprep, File bundleDir, File ramdiskDmg, File root) throws IOException {
        File marker = installingMarker(root);
        File dest = runtimeDir(root);
        File parent = marker.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("cannot create " + parent);
        }
        if (!marker.isFile()) marker.createNewFile();
        Process p = new ProcessBuilder(fwprep.getPath(), "liveexec32", "assemble",
                bundleDir.getPath(), ramdiskDmg.getPath(), dest.getPath())
                .redirectErrorStream(true).start();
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
            throw new IOException(out.isEmpty() ? "fwprep liveexec32 assemble failed" : out);
        }
        Files.deleteIfExists(marker.toPath());
        if (!isInstalled(root)) {
            throw new IOException("LiveExec32 runtime incomplete after assemble");
        }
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

    static String sha256File(File file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        byte[] buf = new byte[65536];
        try (InputStream in = Files.newInputStream(file.toPath())) {
            for (int n; (n = in.read(buf)) != -1; ) {
                digest.update(buf, 0, n);
            }
        }
        return toHex(digest.digest());
    }

    private static String toHex(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) hex.append(String.format("%02x", b & 0xff));
        return hex.toString();
    }

    private static String readAllUtf8(InputStream in) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
        return new String(all.toByteArray(), StandardCharsets.UTF_8);
    }
}
