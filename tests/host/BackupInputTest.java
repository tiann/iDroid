// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/** Exercise the real worker-pipe protocol with synthetic bytes and a stand-in reader. */
public final class BackupInputTest {
    private static Process reader(String code) throws IOException {
        return new ProcessBuilder("sh", "-c", code).start();
    }

    public static void main(String[] args) throws Exception {
        byte[] data = new byte[2 * 1024 * 1024];
        long[] moved = {0};
        Process readAll = reader("cat >/dev/null && printf verified");
        if (BackupInput.send(new ByteArrayInputStream(data), readAll, () -> false, n -> moved[0] += n) != 0
                || moved[0] != data.length) throw new AssertionError("all bytes read");
        Process limit = reader("dd bs=1 count=1 of=/dev/null 2>/dev/null; exit 20");
        moved[0] = 0;
        if (BackupInput.send(new ByteArrayInputStream(data), limit, () -> false, n -> moved[0] += n) != 20
                || moved[0] == data.length) throw new AssertionError("early archive limit");
        Process other = reader("exit 4");
        if (BackupInput.send(new ByteArrayInputStream(data), other, () -> false, n -> {}) != 4)
            throw new AssertionError("other worker failure");
        Process partial = reader("exit 0");
        try {
            BackupInput.send(new ByteArrayInputStream(data), partial, () -> false, n -> {});
            throw new AssertionError("partial delivery reported as success");
        } catch (IOException expected) { }
        IOException documentError = new IOException("provider read failed");
        Process waiting = reader("cat >/dev/null");
        try {
            BackupInput.send(new InputStream() {
                @Override public int read() throws IOException { throw documentError; }
            }, waiting, () -> false, n -> {});
            throw new AssertionError("provider error ignored");
        } catch (IOException e) {
            if (e != documentError) throw e;
        } finally {
            waiting.getOutputStream().close();
            BackupInput.waitFor(waiting);
        }
        Process stopped = reader("exit 20");
        try {
            BackupInput.send(new ByteArrayInputStream(data), stopped, () -> true, n -> {});
            throw new AssertionError("cancelled job reported worker failure");
        } catch (IOException expected) { }
        finally { BackupInput.waitFor(stopped); }

        data[data.length - 1] = 42;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        moved[0] = 0;
        BackupInput.receive(new ByteArrayInputStream(data), output, () -> false, n -> moved[0] += n);
        if (!Arrays.equals(data, output.toByteArray()) || moved[0] != data.length)
            throw new AssertionError("export truncated");

        IOException closeError = new IOException("provider close failed");
        try {
            BackupInput.receive(new ByteArrayInputStream(data), new ByteArrayOutputStream() {
                @Override public void close() throws IOException { throw closeError; }
            }, () -> false, n -> {});
            throw new AssertionError("provider close ignored");
        } catch (IOException e) {
            if (e != closeError) throw e;
        }

        output.reset();
        ByteArrayInputStream source = new ByteArrayInputStream(data);
        try {
            BackupInput.receive(source, output, () -> source.available() < data.length, n -> {});
            throw new AssertionError("cancelled export completed");
        } catch (IOException expected) {
            if (output.size() != 0) throw new AssertionError("wrote after cancellation");
        }
        Process draining = reader("cat >/dev/null");
        source.reset();
        try {
            BackupInput.send(source, draining, () -> source.available() < data.length,
                    n -> { throw new AssertionError("sent after cancellation"); });
            throw new AssertionError("cancelled import completed");
        } catch (IOException expected) { }
        finally {
            draining.getOutputStream().close();
            BackupInput.waitFor(draining);
        }
        System.out.println("BackupInputTest passed");
    }
}
