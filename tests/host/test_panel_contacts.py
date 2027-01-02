# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise PanelView's dispatch when a pointer transition is the only sample of a move."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from test_panel_fallback_publication import block

PANEL = Path(__file__).resolve().parents[2] / "app/src/dev/idroid/panel"

JAVA = r"""
package dev.idroid.panel;

class MotionEvent {
    static final int ACTION_DOWN = 0, ACTION_UP = 1, ACTION_MOVE = 2, ACTION_CANCEL = 3,
            ACTION_POINTER_DOWN = 5, ACTION_POINTER_UP = 6, FLAG_CANCELED = 32;
    final int action, index, time;
    int flags;
    final int[] points;  // pairs of pointer id and x
    MotionEvent(int time, int action, int index, int... points) {
        this.time = time;
        this.action = action;
        this.index = index;
        this.points = points;
    }
    int getActionMasked() { return action; }
    int getFlags() { return flags; }
    int getActionIndex() { return index; }
    int getPointerCount() { return points.length / 2; }
    int getPointerId(int i) { return points[2 * i]; }
    float getX(int i) { return points[2 * i + 1]; }
    float getY(int i) { return 500; }
    int getHistorySize() { return 0; }
    float getHistoricalX(int i, int h) { throw new AssertionError(); }
    float getHistoricalY(int i, int h) { throw new AssertionError(); }
}
class PanelLink {
    static final int DOWN = 0, MOVE = 1, UP = 2, CANCEL = 3;
    static final int STYLUS_DOWN = 3, STYLUS_MOVE = 4, STYLUS_UP = 5, STYLUS_CANCEL = 6;
    String events = "";
    void touch(long t, int f, int phase, float x, float y, boolean pad) {
        events += t + ":" + "DMUC".charAt(phase) + f + "@" + Math.round(1000 * x) + " ";
    }
    void stylus(Object... args) { throw new AssertionError(); }
}
class ViewConfiguration {
    static ViewConfiguration get(Object o) { return new ViewConfiguration(); }
    int getScaledTouchSlop() { return 8; }
}
public class PanelView {
    final PanelLink link = new PanelLink();
    final PenState pen = new PenState(PenState.Target.MOUSE);
    boolean penMouse = true, mac;
    int stylusPointerId = -1, quarterTurns;
    float stylusX, stylusY, defaultAspect;
    Object lock = new Object(), externalHolder;
    enum MacTouchMode { TOUCHSCREEN }
    MacTouchMode touchMode = MacTouchMode.TOUCHSCREEN;
    static class Rect {
        float left, top;
        float width() { return 1000; }
        float height() { return 1000; }
    }
    Rect screen = new Rect();
    int getWidth() { return 1000; }
    int getHeight() { return 1000; }
    Object getContext() { return null; }
    long timeOf(MotionEvent e) { return e.time; }
    long timeOf(MotionEvent e, int h) { throw new AssertionError(); }
    float atRim(float y) { return y; }
    boolean isStylus(MotionEvent e, int i) { return false; }
    boolean penButton(MotionEvent e) { return false; }
    void penPointer(Object... args) { throw new AssertionError(); }
    void sendStylusSample(Object... args) { throw new AssertionError(); }
    void reconcileStaleStylus(long t, boolean down) {}
    void sendBackTouch(Object... args) { throw new AssertionError(); }
    void removeCallbacks(Object o) {}
    void postDelayed(Object o, long t) {}

    __METHODS__

    void run() {
        // Index 0 changes owner. Pointer 7 moves on both transitions, with no MOVE in between.
        sendContacts(new MotionEvent(1, MotionEvent.ACTION_DOWN, 0, 7, 240));
        sendContacts(new MotionEvent(2, MotionEvent.ACTION_POINTER_DOWN, 0, 3, 850, 7, 340));
        sendContacts(new MotionEvent(3, MotionEvent.ACTION_POINTER_UP, 1, 7, 440, 3, 850));
        // No extra move for a stationary pointer, even when a slot is reused.
        sendContacts(new MotionEvent(4, MotionEvent.ACTION_POINTER_DOWN, 1, 7, 440, 5, 850));
        MotionEvent up = new MotionEvent(5, MotionEvent.ACTION_POINTER_UP, 1, 7, 540, 5, 850);
        up.flags = MotionEvent.FLAG_CANCELED;
        sendContacts(up);
        sendContacts(new MotionEvent(6, MotionEvent.ACTION_CANCEL, 0, 7, 540));
        String expected = "1:D0@240 2:M0@340 2:D1@850 3:M0@440 3:U1@850 " +
                          "4:D1@850 5:M0@540 5:C1@850 6:C0@540 ";
        if (!link.events.equals(expected) || !slots.isEmpty()) throw new AssertionError(link.events);
    }
    public static void main(String[] args) { new PanelView().run(); }
}
"""


class PanelContactsTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires JDK")
    def test_surviving_pointer_moves_before_the_transition(self):
        src = (PANEL / "PanelView.java").read_text()
        methods = [block(src, "private final TouchSlots slots =") + ";",
                   block(src, "private final RimTouch rim =") + ";",
                   block(src, "private static float clamp01("), block(src, "private void sendContacts("),
                   block(src, "private void send(long")]
        for helper in ("private void sendSample(", "private void sampleOtherFingers("):
            if helper in src:
                methods.append(block(src, helper))
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "PanelView.java"
            path.write_text(JAVA.replace("__METHODS__", "\n".join(methods)))
            sources = [PANEL / (name + ".java") for name in ("RimTouch", "TouchSlots", "ExternalTrackpad", "PenState")]
            subprocess.run(["javac", "--release", "8", "-d", tmp, path, *sources], check=True, timeout=30)
            subprocess.run(["java", "-cp", tmp, "dev.idroid.panel.PanelView"], check=True, timeout=10)
