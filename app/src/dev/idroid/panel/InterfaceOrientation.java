// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.io.IOException;

/**
 * Which way iOS's interface is turned, as idroid-installd reports it through
 * /dev/idroid-interface-orientation: ikernel writes it to a file beside orientation-lock in the
 * system's home, "1\n" to "4\n" (UIInterfaceOrientation). A desktop window's pointer is placed
 * by it (DesktopShape.pointer), and the window turned for an app that turns iOS on its side
 * (DesktopShape.follow).
 */
final class InterfaceOrientation {
    static final String FILE_NAME = "interface-orientation";
    /**
     * Beside it, from SpringBoard (idroid-orientation.dylib through /dev/idroid-orientation-mask):
     * the orientations the screen in front allows, a UIInterfaceOrientationMask in decimal.
     */
    static final String MASK_NAME = "orientation-mask";

    private final File home;
    private FolderWatch.Listener listener;
    private volatile int turns = -1;
    private volatile int allowed = -1;
    private volatile Runnable changed;

    InterfaceOrientation(File home) {
        this.home = home;
    }

    /** A new system is about to boot: what the last one said goes. */
    static void forget(File home) {
        new File(home, FILE_NAME).delete();
        new File(home, MASK_NAME).delete();
    }

    /** Runs (on the watching thread) when turns() or allowed() changes. */
    void onChange(Runnable r) {
        changed = r;
    }

    /** The orientations the screen in front allows (UIInterfaceOrientationMask); -1 when not known. */
    int allowed() {
        return allowed;
    }

    /** The quarter turns of iOS's interface (DesktopShape.interfaceTurns); -1 when not known. */
    int turns() {
        return turns;
    }

    synchronized void start() {
        if (listener != null) return;
        listener = (event, name) -> {
            if (FILE_NAME.equals(name) || MASK_NAME.equals(name)) read();
        };
        FolderWatch.add(home, listener);
        read();
    }

    synchronized void stop() {
        if (listener != null) FolderWatch.remove(home, listener);
        listener = null;
    }

    private void read() {
        int o = readNumber(FILE_NAME);
        int t = DesktopShape.interfaceTurns(o >= 1 && o <= 4 ? o : 0);
        int m = readNumber(MASK_NAME);
        if (m <= 0) m = -1;
        if (t == turns && m == allowed) return;
        turns = t;
        allowed = m;
        Runnable r = changed;
        if (r != null) r.run();
    }

    /** The number on the first line of home's `name`; -1 when there is none. */
    private int readNumber(String name) {
        File f = new File(home, name);
        if (!f.isFile()) return -1;
        try (java.io.BufferedReader in = new java.io.BufferedReader(new java.io.FileReader(f))) {
            String line = in.readLine();
            return line == null ? -1 : Integer.parseInt(line.trim());
        } catch (IOException | NumberFormatException e) {
            return -1;  // not known: the window's way
        }
    }
}
