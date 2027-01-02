# SPDX-License-Identifier: GPL-3.0-or-later
"""Run MainActivity's screen pinning methods against an Android that refuses to pin."""

from pathlib import Path
import re
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SOURCE = (ROOT / "app/src/dev/idroid/panel/MainActivity.java").read_text()


def method(signature: str) -> str:
    start = SOURCE.index(signature)
    depth = 0
    for i in range(SOURCE.index("{", start), len(SOURCE)):
        depth += {"{": 1, "}": -1}.get(SOURCE[i], 0)
        if depth == 0:
            return SOURCE[start:i + 1]
    raise AssertionError(signature)


HARNESS = """
public class Pin {
    static final int LOCK_TASK_MODE_NONE = 0;
    boolean resumed = true, pinAttemptedThisVisit, pinnedNow;
    int asked, toasts;
    RuntimeException refusal;
    boolean hasWindowFocus() { return true; }
    boolean isFinishing() { return false; }
    boolean isInPictureInPictureMode() { return false; }
    boolean wantsScreenPin() { return true; }
    boolean isScreenPinned() { return pinnedNow; }
    void unpinIfPinned() {}
    void startLockTask() { ++asked; if (refusal != null) throw refusal; }
    static void log(String text, Throwable e) {}
    void toast() { ++toasts; }
    METHODS
    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }
    public static void main(String[] args) {
        // The first is AOSP's (ActivityTaskManagerService), the second a Samsung phone's (#4624).
        RuntimeException[] refusals = {
            new IllegalArgumentException("Invalid task, not in foreground"),
            new IllegalArgumentException("startLockTaskMode: Can't lock due to auth"),
            new IllegalStateException(), new SecurityException(),
        };
        for (RuntimeException e : refusals) {
            Pin p = new Pin();
            p.refusal = e;
            p.maybePinScreen();
            check(p.asked == 1, "asked at focus");
            // A refusal is not the visit's one attempt: it was never taken, so the next resume
            // asks again. It is spent only when Android took the request.
            p.maybePinScreen();
            check(p.asked == 2, "a refusal does not spend the visit's attempt");
            p.toggleScreenPin();
            check(p.asked == 3 && p.toasts == 1, "the button says it cannot");
        }
        // A refusal is retried, and the retry Android takes ends the asking for this visit.
        Pin retried = new Pin();
        retried.refusal = refusals[0];
        retried.maybePinScreen();
        check(retried.asked == 1, "asked at focus");
        retried.refusal = null;
        retried.maybePinScreen();
        check(retried.asked == 2, "a refusal is retried");
        retried.maybePinScreen();
        check(retried.asked == 2, "the retry Android took ends the visit's asking");

        // A manual Pin that Android took spends the visit's attempt, so cancelling the system
        // confirmation and returning focus while still unpinned does not ask again.
        Pin manual = new Pin();
        manual.refusal = refusals[1];
        manual.maybePinScreen();
        check(manual.asked == 1, "the automatic request was refused");
        manual.refusal = null;
        manual.toggleScreenPin();
        check(manual.asked == 2 && manual.pinAttemptedThisVisit, "the manual request was taken");
        manual.maybePinScreen();
        check(manual.asked == 2, "focus returning does not ask again after a manual pin");

        // A pin that worked does spend it: a later resume does not ask a second time.
        Pin pinned = new Pin();
        pinned.maybePinScreen();
        check(pinned.asked == 1, "the first attempt is made");
        pinned.maybePinScreen();
        check(pinned.asked == 1, "a pin that worked is not asked again");
        // The user's own unpin does not rearm the asking: the visit's attempt stays spent, so a
        // restore cannot pin again on its own. Both facts come from the code, not from the test:
        // maybePinScreen() spends the attempt, and toggleScreenPin()'s unpin must not clear it.
        Pin off = new Pin();
        off.maybePinScreen();
        check(off.asked == 1 && off.pinAttemptedThisVisit, "the first attempt is made and spent");
        off.pinnedNow = true;   // Android now reports the panel as pinned
        off.toggleScreenPin();  // the user unpins it
        check(off.pinAttemptedThisVisit, "the user's unpin keeps the visit's attempt spent");
        off.pinnedNow = false;
        off.maybePinScreen();
        check(off.asked == 1, "an unpinned visit does not ask again on its own");
        // A restored visit keeps the guard, whichever process wrote the bundle.
        check(restorePinAttempted(true, true), "a restored visit keeps the attempt");
        check(!restorePinAttempted(true, false), "nothing restores an attempt never made");
        check(!restorePinAttempted(false, true), "no bundle, no attempt");
    }
}
"""


class ScreenPin(unittest.TestCase):
    def test_refusal_does_not_end_the_app(self) -> None:
        body = (method("private void maybePinScreen()") + "\n" + method("void toggleScreenPin()") + "\n"
                + method("static boolean restorePinAttempted("))
        body = body.replace("android.util.Log.w(\"iDroid\", ", "log(")
        body, shown = re.subn(r"android\.widget\.Toast\.makeText\(.*?\)\.show\(\);", "toast();", body,
                              flags=re.S)
        self.assertEqual(shown, 1)
        with tempfile.TemporaryDirectory() as folder:
            source = Path(folder) / "Pin.java"
            source.write_text(HARNESS.replace("METHODS", body))
            subprocess.run(["javac", "-d", folder, source], check=True)
            run = subprocess.run(["java", "-cp", folder, "Pin"], capture_output=True, text=True)
            self.assertEqual(run.returncode, 0, run.stderr)


if __name__ == "__main__":
    unittest.main()
