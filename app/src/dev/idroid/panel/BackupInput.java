// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/** Feed the reader and preserve its verdict even if it stops consuming the archive early. */
final class BackupInput {
    static int send(InputStream document, Process reader, BooleanSupplier cancelled, LongConsumer progress)
            throws IOException {
        OutputStream pipe = reader.getOutputStream();
        byte[] buffer = new byte[128 * 1024];
        IOException pipeError = null;
        while (!cancelled.getAsBoolean()) {
            // A document-provider failure is not a reader verdict. Let the caller terminate
            // its worker without waiting for a process that may still be waiting for input.
            int n = document.read(buffer);
            if (n == -1 || cancelled.getAsBoolean()) break;
            try { pipe.write(buffer, 0, n); }
            catch (IOException e) { pipeError = e; break; }
            progress.accept(n);
        }
        if (cancelled.getAsBoolean()) throw new IOException("cancelled");
        try { pipe.close(); }
        catch (IOException e) { if (pipeError == null) pipeError = e; }
        // fwprep emits only a staged path and counts, after input processing.
        InputStream result = reader.getInputStream();
        while (result.read(buffer) != -1) { }
        int status = waitFor(reader);
        if (cancelled.getAsBoolean()) throw new IOException("cancelled");
        if (pipeError != null && status == 0) throw pipeError;
        return status;
    }

    // The provider may report a failed write only when closing the new document.
    static void receive(InputStream archive, OutputStream document, BooleanSupplier cancelled,
                        LongConsumer progress) throws IOException {
        try (OutputStream out = document) {
            byte[] buffer = new byte[128 * 1024];
            while (!cancelled.getAsBoolean()) {
                int n = archive.read(buffer);
                if (cancelled.getAsBoolean()) break;
                if (n == -1) return;
                out.write(buffer, 0, n);
                progress.accept(n);
            }
            throw new IOException("cancelled");
        }
    }

    static int waitFor(Process p) {
        boolean interrupted = false;
        try {
            for (;;) {
                try { return p.waitFor(); }
                catch (InterruptedException e) { interrupted = true; }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
