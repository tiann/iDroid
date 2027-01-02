# SPDX-License-Identifier: GPL-3.0-or-later
"""Compile the real system-bar owner and exercise surface control, cancellation and release."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[2]
STUBS = {
    "android/annotation/TargetApi.java": "package android.annotation; public @interface TargetApi { int value(); }",
    "android/graphics/Color.java": "package android.graphics; public class Color { public static final int TRANSPARENT=0; }",
    "android/graphics/Insets.java": "package android.graphics; public class Insets { }",
    "android/os/Build.java": "package android.os; public class Build { public static class VERSION { public static int SDK_INT=30; } }",
    "android/os/CancellationSignal.java": """package android.os;
        public class CancellationSignal {
            public boolean canceled; public Runnable onCancel;
            public void cancel() {
                android.view.WindowInsetsController.checkMutation();
                if(canceled) return;
                canceled=true; if(onCancel!=null) onCancel.run();
            }
        }""",
    "android/view/View.java": """package android.view;
        public class View {
            public final java.util.List<Runnable> posted=new java.util.ArrayList<>();
            public void removeCallbacks(Runnable r) { posted.remove(r); }
            public boolean post(Runnable r) { posted.add(r); return true; }
            public void drain() { java.util.List<Runnable> list=new java.util.ArrayList<>(posted); posted.clear(); for (Runnable r:list) r.run(); }
            public void settle() {
                for(int i=0;!posted.isEmpty();i++) {
                    if(i==10) throw new AssertionError("callback retry loop");
                    drain();
                }
            }
        }""",
    "android/view/WindowManager.java": """package android.view;
        public class WindowManager { public static class LayoutParams {
            public static final int FLAG_TRANSLUCENT_STATUS=1, FLAG_TRANSLUCENT_NAVIGATION=2, FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS=4;
            public int flags=19;
        } }""",
    "android/view/Window.java": """package android.view;
        public class Window {
            public int status=11, navigation=22, divider=33;
            public boolean statusContrast=true, navigationContrast=true;
            public final WindowManager.LayoutParams attrs=new WindowManager.LayoutParams();
            public final View decor=new View();
            public final WindowInsetsController insets=new WindowInsetsController();
            public int getStatusBarColor() { return status; }
            public int getNavigationBarColor() { return navigation; }
            public int getNavigationBarDividerColor() { return divider; }
            public boolean isStatusBarContrastEnforced() { return statusContrast; }
            public boolean isNavigationBarContrastEnforced() { return navigationContrast; }
            public void setStatusBarColor(int color) { status=color; }
            public void setNavigationBarColor(int color) { navigation=color; }
            public void setNavigationBarDividerColor(int color) { divider=color; }
            public void setStatusBarContrastEnforced(boolean on) { statusContrast=on; }
            public void setNavigationBarContrastEnforced(boolean on) { navigationContrast=on; }
            public WindowManager.LayoutParams getAttributes() { return attrs; }
            public void setFlags(int flags,int mask) { attrs.flags=(attrs.flags & ~mask) | (flags & mask); }
            public WindowInsetsController getInsetsController() { return insets; }
            public View getDecorView() { return decor; }
        }""",
    "android/view/WindowInsets.java": """package android.view;
        public class WindowInsets { public static class Type {
            public static int statusBars() { return 1; } public static int navigationBars() { return 2; }
        } }""",
    "android/view/WindowInsetsAnimationControlListener.java": """package android.view;
        public interface WindowInsetsAnimationControlListener {
            void onReady(WindowInsetsAnimationController c,int types);
            void onFinished(WindowInsetsAnimationController c);
            void onCancelled(WindowInsetsAnimationController c);
        }""",
    "android/view/WindowInsetsAnimationController.java": """package android.view;
        import android.graphics.Insets;
        public class WindowInsetsAnimationController {
            public final Insets hidden=new Insets(); public Insets current;
            public float alpha=1; public boolean ready=true, finished, canceled; public int writes;
            public WindowInsetsAnimationControlListener listener;
            public Insets getHiddenStateInsets() { return hidden; }
            public boolean isReady() { return ready; }
            public void setInsetsAndAlpha(Insets insets,float alpha,float fraction) {
                WindowInsetsController.checkMutation();
                if(!ready) throw new AssertionError("write after control ended");
                current=insets; this.alpha=alpha; writes++;
            }
            public void finish(boolean shown) {
                WindowInsetsController.checkMutation();
                if(!ready) throw new AssertionError("finish after control ended");
                if(shown) throw new AssertionError("released as visible");
                ready=false; finished=true;
                if(listener!=null) WindowInsetsController.callback(() -> listener.onFinished(this));
            }
        }""",
    "android/view/WindowInsetsController.java": """package android.view;
        import android.os.CancellationSignal;
        public class WindowInsetsController {
            public static final int BEHAVIOR_DEFAULT=1;
            public interface OnControllableInsetsChangedListener { void onControllableInsetsChanged(WindowInsetsController c,int types); }
            private static int callbacks;
            public static void checkMutation() {
                if(callbacks!=0) throw new IllegalStateException("new insets operation during framework callback");
            }
            public static void callback(Runnable action) {
                callbacks++; try { action.run(); } finally { callbacks--; }
            }
            public int behavior=2, requests, hiddenTypes, hides, controllableTypes=3;
            public boolean deliverReady=true, reject;
            public WindowInsetsAnimationController surface;
            public WindowInsetsAnimationControlListener pending;
            public CancellationSignal cancellation;
            public OnControllableInsetsChangedListener changes;
            public int getSystemBarsBehavior() { return behavior; }
            public void setSystemBarsBehavior(int behavior) { this.behavior=behavior; }
            public void hide(int types) { checkMutation(); hiddenTypes=types; hides++; notifyControllable(); }
            public void notifyControllable() {
                if(changes!=null) callback(() -> changes.onControllableInsetsChanged(this,controllableTypes));
            }
            public void addOnControllableInsetsChangedListener(OnControllableInsetsChangedListener l) { changes=l; notifyControllable(); }
            public void removeOnControllableInsetsChangedListener(OnControllableInsetsChangedListener l) { if(changes==l) changes=null; }
            public void controlWindowInsetsAnimation(int types,long duration,Object interpolator,CancellationSignal signal,WindowInsetsAnimationControlListener l) {
                checkMutation();
                if(types!=3 || duration!=-1) throw new AssertionError("wrong bars or lifetime");
                requests++; cancellation=signal; pending=l;
                WindowInsetsAnimationController next=new WindowInsetsAnimationController();
                surface=next; next.listener=l; next.ready=false;
                signal.onCancel=() -> cancel(next);
                if(reject) cancel(next);
                else if(deliverReady) { next.ready=true; callback(() -> l.onReady(next,types)); }
                notifyControllable();
            }
            public void cancel(WindowInsetsAnimationController target) {
                if(target.finished || target.canceled) return;
                boolean wasReady=target.ready; target.ready=false; target.canceled=true;
                callback(() -> {
                    target.listener.onCancelled(wasReady ? target : null);
                    notifyControllable(); notifyControllable();
                });
            }
            public void revoke() { cancel(surface); }
        }""",
}

REPLAY = r"""package dev.idroid.panel;
import android.os.Build;
import android.os.CancellationSignal;
import android.view.*;
public class GestureSystemBarsReplay {
    static void check(boolean ok,String message) { if(!ok) throw new AssertionError(message); }
    static void restored(Window w) {
        check(w.status==11 && w.navigation==22 && w.divider==33,"bar colors not restored");
        check(w.statusContrast && w.navigationContrast,"bar contrasts not restored");
        check(w.attrs.flags==83,"restoring bar flags changed another flag");
    }
    static Window window() { Window w=new Window(); w.attrs.flags|=64; return w; }
    static void hidden(Window w) {
        check(w.insets.surface.current==w.insets.surface.hidden && w.insets.surface.alpha==0,
                "bar surfaces not hidden");
    }
    public static void main(String[] args) {
        Window w=window();
        GestureSystemBars bars=new GestureSystemBars(w);
        bars.setBlocked(true);
        check(w.status==0 && w.navigation==0 && w.divider==0,"bar backgrounds still visible");
        check(!w.statusContrast && !w.navigationContrast,"contrast protection still draws a scrim");
        check(w.insets.requests==0 && w.decor.posted.size()==1,"start or controllability mutated insets inline");
        w.decor.drain();
        check(w.insets.requests==1 && w.decor.posted.size()==1,"ready callback did not queue surface update");
        check(w.insets.behavior==1 && w.insets.hiddenTypes==3,"transient behavior still enabled");
        w.decor.settle(); hidden(w);
        bars.keepHidden(); bars.keepHidden(); bars.setBlocked(true);
        check(w.decor.posted.size()==1,"repeated touches did not coalesce");
        w.decor.settle();
        check(w.insets.requests==1 && w.insets.surface.writes==1,"live controller unnecessarily replaced or redrawn");
        WindowInsetsAnimationController revoked=w.insets.surface;
        WindowInsetsAnimationControlListener previous=w.insets.pending;
        int hides=w.insets.hides;
        w.insets.revoke();
        check(w.insets.hides==hides && w.insets.requests==1,"cancel callback mutated insets inline");
        check(w.decor.posted.size()==1,"cancel and controllability did not coalesce");
        WindowInsetsController.callback(() -> { previous.onCancelled(revoked); previous.onFinished(revoked); });
        check(w.decor.posted.size()==1,"duplicate terminal callbacks queued another retry");
        w.decor.settle(); hidden(w);
        check(w.insets.requests==2 && !revoked.finished,"revoked surfaces mishandled");
        WindowInsetsAnimationController active=w.insets.surface;
        CancellationSignal cancellation=w.insets.cancellation;
        bars.keepHidden();
        final GestureSystemBars stopping=bars;
        WindowInsetsController.callback(() -> stopping.setBlocked(false));
        restored(w);
        check(!active.finished && !cancellation.canceled,"stop mutated controller inside callback");
        check(w.insets.behavior==2 && w.insets.changes==null && w.decor.posted.size()==1,"stop leaked pending recapture");
        w.decor.settle();
        check(active.finished && cancellation.canceled,"surface control leaked on release");
        bars.keepHidden(); bars.setBlocked(false); w.decor.settle();
        check(w.insets.requests==2,"unblocked window requested surface control");

        w=window(); w.insets.reject=true;
        bars=new GestureSystemBars(w); bars.setBlocked(true); w.decor.settle();
        check(w.insets.requests==1 && w.decor.posted.isEmpty(),"rejected request retries without a new event");
        w.insets.notifyControllable(); w.decor.settle();
        check(w.insets.requests==1,"unchanged controllability retries a rejected request");
        w.insets.reject=false; bars.keepHidden(); w.decor.settle(); hidden(w);
        check(w.insets.requests==2,"next touch does not retry rejected request");
        bars.setBlocked(false); w.decor.settle(); restored(w);

        w=window(); w.insets.deliverReady=false;
        bars=new GestureSystemBars(w); bars.setBlocked(true); w.decor.settle();
        w.insets.revoke(); w.decor.settle();
        check(w.insets.requests==1,"asynchronous rejection loops on its controllability callbacks");
        w.insets.deliverReady=true;
        w.insets.controllableTypes=0; w.insets.notifyControllable(); w.decor.settle();
        check(w.insets.requests==1,"unavailable bars trigger a request");
        w.insets.controllableTypes=3; w.insets.notifyControllable(); w.decor.settle(); hidden(w);
        check(w.insets.requests==2,"regained controllability does not retry a rejected request");
        bars.setBlocked(false); w.decor.settle(); restored(w);

        w=window(); w.insets.deliverReady=false;
        bars=new GestureSystemBars(w); bars.setBlocked(true); w.decor.settle();
        final WindowInsetsAnimationControlListener late=w.insets.pending;
        cancellation=w.insets.cancellation;
        bars.setBlocked(false); w.decor.settle();
        check(cancellation.canceled,"pending request not canceled on stop");
        final WindowInsetsAnimationController stale=new WindowInsetsAnimationController();
        stale.listener=late;
        WindowInsetsController.callback(() -> late.onReady(stale,3));
        check(!stale.finished && w.decor.posted.size()==1,"late ready controller released inline");
        w.decor.settle();
        check(stale.finished && w.insets.requests==1,"late callback revived capture");
        restored(w);

        w=window(); bars=new GestureSystemBars(w);
        bars.setBlocked(true); bars.setBlocked(false); w.decor.settle();
        check(w.insets.requests==0 && w.insets.behavior==2,"stop before initial task did not cancel capture");
        restored(w);

        w=window(); bars=new GestureSystemBars(w); bars.setBlocked(true); w.decor.settle();
        active=w.insets.surface;
        bars.setBlocked(false); w.insets.revoke(); w.decor.settle();
        check(active.canceled && !active.finished && w.insets.requests==1,"stop finished an already canceled controller");
        restored(w);

        w=window(); bars=new GestureSystemBars(w); bars.setBlocked(true); w.decor.settle();
        active=w.insets.surface; final WindowInsetsAnimationControlListener old=w.insets.pending;
        bars.setBlocked(false); bars.setBlocked(true); w.decor.settle(); hidden(w);
        check(active.finished && w.insets.requests==2 && w.insets.behavior==1,"rapid restart leaked old capture or bar behavior");
        final WindowInsetsAnimationController oldSurface=active;
        WindowInsetsController.callback(() -> { old.onCancelled(oldSurface); old.onFinished(oldSurface); });
        w.decor.settle();
        check(w.insets.requests==2 && w.insets.surface.isReady(),"old terminal callback changed new session");
        final WindowInsetsAnimationController oldReady=new WindowInsetsAnimationController();
        oldReady.listener=old;
        WindowInsetsController.callback(() -> old.onReady(oldReady,3));
        w.decor.settle();
        check(oldReady.finished && w.insets.requests==2 && w.insets.surface.isReady(),"old ready callback changed new session");
        bars.setBlocked(false); w.decor.settle(); restored(w);

        Build.VERSION.SDK_INT=29;
        w=window();
        bars=new GestureSystemBars(w); bars.setBlocked(true); bars.keepHidden();
        check(w.insets.requests==0 && w.decor.posted.isEmpty() && !w.navigationContrast,"Android 10 fallback is not isolated");
        bars.setBlocked(false); restored(w);
        System.out.println("PASS: deferred callbacks, coalescing, rejection, release, restarts and Android 10");
    }
}
"""


class GestureSystemBarsTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires JDK")
    def test_surface_lifetime(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            sources = []
            for name, text in {**STUBS, "dev/idroid/panel/GestureSystemBarsReplay.java": REPLAY}.items():
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("// SPDX-License-Identifier: GPL-3.0-or-later\n" + text, encoding="utf-8")
                sources.append(str(path))
            sources.append(str(ROOT / "app/src/dev/idroid/panel/GestureSystemBars.java"))
            subprocess.run(["javac", "--release", "8", "-encoding", "UTF-8", "-d", str(root), *sources], check=True, timeout=30)
            subprocess.run(["java", "-cp", str(root), "dev.idroid.panel.GestureSystemBarsReplay"], check=True, timeout=10)

    def test_short_descriptions(self):
        for locale in ("values-zh", "values-b+zh+Hant"):
            texts = ET.parse(ROOT / "app/res" / locale / "android_gestures.xml").getroot()
            for entry in texts:
                if entry.attrib["name"] in ("android_gestures_detail", "android_gestures_conflict", "android_gestures_shortcut_detail", "android_gestures_screenshot", "android_gestures_count_hint"):
                    with self.subTest(locale=locale, key=entry.attrib["name"]):
                        self.assertLessEqual(len(entry.text), 20)
                        self.assertNotIn("\n", entry.text)


if __name__ == "__main__":
    unittest.main()
