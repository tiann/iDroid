# SPDX-License-Identifier: GPL-3.0-or-later

import pathlib
import shutil
import subprocess
import tempfile
import textwrap
import unittest


ROOT = pathlib.Path(__file__).resolve().parents[2]
EXTERNAL_DISPLAY = ROOT / "app/src/dev/idroid/panel/ExternalDisplay.java"


def write_java(base: pathlib.Path, rel: str, body: str) -> pathlib.Path:
    path = base / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(textwrap.dedent(body).lstrip(), encoding="utf-8")
    return path


def create_stubs(src: pathlib.Path) -> list[pathlib.Path]:
    files = []
    files.append(write_java(src, "android/annotation/TargetApi.java", """
        package android.annotation;
        public @interface TargetApi { int value(); }
    """))
    files.append(write_java(src, "android/content/Context.java", """
        package android.content;
        public class Context {
            public <T> T getSystemService(Class<T> c) { return null; }
        }
    """))
    files.append(write_java(src, "android/app/Activity.java", """
        package android.app;
        import android.content.Context;
        import android.hardware.display.DisplayManager;
        import android.view.Display;
        import android.view.WindowManager;
        public class Activity extends Context {
            public DisplayManager dm;
            public Display display;
            public boolean finishing, destroyed;
            @Override @SuppressWarnings("unchecked")
            public <T> T getSystemService(Class<T> c) {
                if (c == DisplayManager.class) return (T) dm;
                return null;
            }
            public Display getDisplay() { return display; }
            public WindowManager getWindowManager() { return new WindowManager(display); }
            public boolean isFinishing() { return finishing; }
            public boolean isDestroyed() { return destroyed; }
        }
    """))
    files.append(write_java(src, "android/content/DialogInterface.java", """
        package android.content;
        public interface DialogInterface {
            interface OnDismissListener { void onDismiss(DialogInterface dialog); }
        }
    """))
    files.append(write_java(src, "android/app/Presentation.java", """
        package android.app;
        import android.content.Context;
        import android.content.DialogInterface;
        import android.os.Bundle;
        import android.view.Display;
        import android.view.SurfaceHolder;
        import android.view.SurfaceView;
        import android.view.View;
        import android.view.Window;
        import android.view.WindowManager;
        public class Presentation implements DialogInterface {
            public enum Mode { NORMAL, SYNC_SURFACE, SYNC_DISMISS, THROW_INVALID_DISPLAY }
            public static Mode nextMode = Mode.NORMAL;
            public static int showCalls;
            public static int dismissCalls;
            public static Presentation lastShown;
            private final Context ctx;
            private final Display display;
            private OnDismissListener dismissListener;
            private SurfaceView content;
            private boolean showing;
            public Presentation(Context ctx, Display display) {
                this.ctx = ctx;
                this.display = display;
            }
            public Context getContext() { return ctx; }
            public Display getDisplay() { return display; }
            public Window getWindow() { return null; }
            public boolean isShowing() { return showing; }
            public void setCancelable(boolean b) {}
            public void setCanceledOnTouchOutside(boolean b) {}
            public void setOnDismissListener(OnDismissListener l) { dismissListener = l; }
            public void setContentView(View v) { content = (SurfaceView) v; }
            protected void onCreate(Bundle b) {}
            protected void onStop() {}
            public void onWindowFocusChanged(boolean hasFocus) {}
            public boolean dispatchKeyEvent(android.view.KeyEvent event) { return false; }
            public void onBackPressed() {}
            public boolean dispatchGenericMotionEvent(android.view.MotionEvent event) { return false; }
            public boolean dispatchTouchEvent(android.view.MotionEvent event) { return false; }
            public void show() {
                showCalls++;
                lastShown = this;
                Mode mode = nextMode;
                if (mode == Mode.THROW_INVALID_DISPLAY) {
                    throw new WindowManager.InvalidDisplayException("display removed");
                }
                showing = true;
                onCreate(null);
                if (mode == Mode.SYNC_SURFACE && content != null) {
                    SurfaceHolder h = content.getHolder();
                    if (h.callback != null) h.callback.surfaceCreated(h);
                } else if (mode == Mode.SYNC_DISMISS) {
                    showing = false;
                    if (dismissListener != null) dismissListener.onDismiss(this);
                }
            }
            public void dismiss() {
                dismissCalls++;
                showing = false;
                if (dismissListener != null) dismissListener.onDismiss(this);
            }
            public void triggerDismiss() {
                showing = false;
                if (dismissListener != null) dismissListener.onDismiss(this);
            }
        }
    """))
    files.append(write_java(src, "android/graphics/Color.java", """
        package android.graphics;
        public class Color { public static final int BLACK = 0xff000000; }
    """))
    files.append(write_java(src, "android/graphics/Rect.java", """
        package android.graphics;
        public class Rect {
            public int left, top, right, bottom;
            public Rect(int l, int t, int r, int b) { left = l; top = t; right = r; bottom = b; }
            public int width() { return right - left; }
            public int height() { return bottom - top; }
        }
    """))
    files.append(write_java(src, "android/graphics/drawable/Drawable.java", """
        package android.graphics.drawable;
        public class Drawable {}
    """))
    files.append(write_java(src, "android/graphics/drawable/ColorDrawable.java", """
        package android.graphics.drawable;
        public class ColorDrawable extends Drawable { public ColorDrawable(int c) {} }
    """))
    files.append(write_java(src, "android/os/Build.java", """
        package android.os;
        public class Build { public static class VERSION { public static int SDK_INT = 33; } }
    """))
    files.append(write_java(src, "android/os/Bundle.java", """
        package android.os;
        public class Bundle {}
    """))
    files.append(write_java(src, "android/os/Looper.java", """
        package android.os;
        public class Looper { public static Looper getMainLooper() { return new Looper(); } }
    """))
    files.append(write_java(src, "android/os/Handler.java", """
        package android.os;
        public class Handler { public Handler(Looper l) {} }
    """))
    files.append(write_java(src, "android/util/DisplayMetrics.java", """
        package android.util;
        public class DisplayMetrics { public int widthPixels, heightPixels; }
    """))
    files.append(write_java(src, "android/hardware/display/DisplayManager.java", """
        package android.hardware.display;
        import android.os.Handler;
        import android.view.Display;
        public class DisplayManager {
            public static final String DISPLAY_CATEGORY_PRESENTATION = "presentation";
            public interface DisplayListener {
                void onDisplayAdded(int id);
                void onDisplayRemoved(int id);
                void onDisplayChanged(int id);
            }
            public Display[] presentations = new Display[0];
            public void registerDisplayListener(DisplayListener l, Handler h) {}
            public void unregisterDisplayListener(DisplayListener l) {}
            public Display[] getDisplays(String category) { return presentations; }
            public Display getDisplay(int id) {
                for (Display d : presentations) if (d.getDisplayId() == id) return d;
                return null;
            }
        }
    """))
    files.append(write_java(src, "android/view/Display.java", """
        package android.view;
        import android.util.DisplayMetrics;
        public class Display {
            public static final int DEFAULT_DISPLAY = 0;
            public static final int INVALID_DISPLAY = -1;
            public static final int STATE_OFF = 1;
            public static final int STATE_ON = 2;
            private final int id, state, width, height;
            private final String name;
            public Display(int id, int state, String name, int width, int height) {
                this.id = id;
                this.state = state;
                this.name = name;
                this.width = width;
                this.height = height;
            }
            public int getDisplayId() { return id; }
            public int getState() { return state; }
            public String getName() { return name; }
            public void getRealMetrics(DisplayMetrics dm) {
                dm.widthPixels = width;
                dm.heightPixels = height;
            }
        }
    """))
    files.append(write_java(src, "android/view/KeyEvent.java", """
        package android.view;
        public class KeyEvent {}
    """))
    files.append(write_java(src, "android/view/MotionEvent.java", """
        package android.view;
        public class MotionEvent {}
    """))
    files.append(write_java(src, "android/view/PointerIcon.java", """
        package android.view;
        import android.content.Context;
        public class PointerIcon {
            public static final int TYPE_NULL = 0;
            public static PointerIcon getSystemIcon(Context c, int type) { return new PointerIcon(); }
        }
    """))
    files.append(write_java(src, "android/view/SurfaceHolder.java", """
        package android.view;
        import android.graphics.Rect;
        public class SurfaceHolder {
            public interface Callback {
                void surfaceCreated(SurfaceHolder holder);
                void surfaceChanged(SurfaceHolder holder, int format, int width, int height);
                void surfaceDestroyed(SurfaceHolder holder);
            }
            public Callback callback;
            public Rect frame = new Rect(0, 0, 1920, 1080);
            public void addCallback(Callback cb) { callback = cb; }
            public Rect getSurfaceFrame() { return frame; }
        }
    """))
    files.append(write_java(src, "android/view/View.java", """
        package android.view;
        public class View {
            public static final int SYSTEM_UI_FLAG_IMMERSIVE_STICKY = 1;
            public static final int SYSTEM_UI_FLAG_FULLSCREEN = 2;
            public static final int SYSTEM_UI_FLAG_HIDE_NAVIGATION = 4;
            public static final int SYSTEM_UI_FLAG_LAYOUT_STABLE = 8;
            public static final int SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION = 16;
            public static final int SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN = 32;
            public interface OnApplyWindowInsetsListener {
                WindowInsets onApplyWindowInsets(View v, WindowInsets insets);
            }
            public void setFocusable(boolean b) {}
            public void setFocusableInTouchMode(boolean b) {}
            public void setPointerIcon(PointerIcon p) {}
            public boolean requestFocus() { return true; }
            public int getWidth() { return 1920; }
            public int getHeight() { return 1080; }
            public void setOnApplyWindowInsetsListener(OnApplyWindowInsetsListener l) {}
            public WindowInsets onApplyWindowInsets(WindowInsets insets) { return insets; }
            public void setSystemUiVisibility(int f) {}
            public void removeCallbacks(Runnable r) {}
            public void postDelayed(Runnable r, long ms) {}
        }
    """))
    files.append(write_java(src, "android/view/SurfaceView.java", """
        package android.view;
        import android.content.Context;
        public class SurfaceView extends View {
            private final SurfaceHolder holder = new SurfaceHolder();
            public SurfaceView(Context c) {}
            public SurfaceHolder getHolder() { return holder; }
        }
    """))
    files.append(write_java(src, "android/view/Window.java", """
        package android.view;
        import android.graphics.drawable.Drawable;
        public class Window {
            public void setBackgroundDrawable(Drawable d) {}
            public void clearFlags(int f) {}
            public void addFlags(int f) {}
            public void setDecorFitsSystemWindows(boolean b) {}
            public View getDecorView() { return new View(); }
            public View peekDecorView() { return null; }
            public WindowInsetsController getInsetsController() { return null; }
        }
    """))
    files.append(write_java(src, "android/view/WindowInsets.java", """
        package android.view;
        public class WindowInsets {
            public static class Type {
                public static int statusBars() { return 1; }
                public static int navigationBars() { return 2; }
                public static int systemBars() { return 3; }
            }
            public boolean isVisible(int t) { return false; }
        }
    """))
    files.append(write_java(src, "android/view/WindowInsetsController.java", """
        package android.view;
        public interface WindowInsetsController {
            int BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE = 2;
            void setSystemBarsBehavior(int b);
            void hide(int t);
        }
    """))
    files.append(write_java(src, "android/view/WindowManager.java", """
        package android.view;
        public class WindowManager {
            public static class LayoutParams {
                public static final int FLAG_NOT_FOCUSABLE = 8;
                public static final int FLAG_KEEP_SCREEN_ON = 128;
                public static final int FLAG_ALT_FOCUSABLE_IM = 131072;
            }
            public static class InvalidDisplayException extends RuntimeException {
                private static final long serialVersionUID = 1L;
                public InvalidDisplayException(String msg) { super(msg); }
            }
            private final Display def;
            public WindowManager(Display def) { this.def = def; }
            public Display getDefaultDisplay() { return def; }
        }
    """))
    files.append(write_java(src, "dev/idroid/panel/Device.java", """
        package dev.idroid.panel;
        import android.content.Context;
        enum Device {
            MAC, TV;
            static Device current(Context c) { return MAC; }
        }
    """))
    files.append(write_java(src, "dev/idroid/panel/PanelView.java", """
        package dev.idroid.panel;
        import android.view.SurfaceView;
        import java.util.ArrayList;
        import java.util.List;
        class PanelView {
            final List<String> surfaceEvents = new ArrayList<>();
            void setExternalSurface(SurfaceView view, int width, int height) {
                surfaceEvents.add((view == null ? "null" : "view") + ":" + width + "x" + height);
            }
        }
    """))
    files.append(write_java(src, "dev/idroid/panel/ExternalDisplayTest.java", """
        package dev.idroid.panel;
        import android.app.Activity;
        import android.app.Presentation;
        import android.hardware.display.DisplayManager;
        import android.view.Display;
        import android.view.KeyEvent;
        import android.view.MotionEvent;
        import java.util.ArrayList;
        import java.util.List;
        public class ExternalDisplayTest {
            static class RecordingHost implements ExternalDisplay.Host {
                final List<String> states = new ArrayList<>();
                final List<Boolean> focus = new ArrayList<>();
                @Override public void onExternalDisplayChanged(boolean available, boolean active, String label) {
                    states.add(available + "," + active + "," + label);
                }
                @Override public boolean onKey(KeyEvent e) { return false; }
                @Override public boolean onPointer(MotionEvent e, int w, int h, boolean t) { return false; }
                @Override public void onBack() {}
                @Override public void onFocus(boolean focused) { focus.add(focused); }
            }
            static void expect(boolean ok, String msg) {
                if (!ok) throw new AssertionError(msg);
            }
            static Activity makeActivity(Display ext) {
                Activity a = new Activity();
                a.display = new Display(Display.DEFAULT_DISPLAY, Display.STATE_ON, "Phone", 1080, 2340);
                a.dm = new DisplayManager();
                a.dm.presentations = new Display[]{ext};
                return a;
            }
            public static void main(String[] args) {
                Display hdmi = new Display(2, Display.STATE_ON, "HDMI", 1920, 1080);

                // 1. Synchronous surfaceCreated inside Presentation.show() must attach the surface.
                Presentation.nextMode = Presentation.Mode.SYNC_SURFACE;
                PanelView pv1 = new PanelView();
                RecordingHost h1 = new RecordingHost();
                ExternalDisplay ed1 = new ExternalDisplay(makeActivity(hdmi), pv1, h1);
                ed1.start();
                expect(pv1.surfaceEvents.size() == 1 && "view:1920x1080".equals(pv1.surfaceEvents.get(0)),
                        "expected synchronous surfaceCreated to attach surface, got " + pv1.surfaceEvents);
                expect(h1.states.equals(java.util.Arrays.asList("true,true,HDMI (1920x1080)")),
                        "unexpected state events: " + h1.states);
                ed1.stop();
                expect("null:0x0".equals(pv1.surfaceEvents.get(pv1.surfaceEvents.size() - 1)),
                        "stop must detach surface: " + pv1.surfaceEvents);

                // 2. Synchronous onDismiss inside Presentation.show() must not be ignored or overwritten.
                Presentation.nextMode = Presentation.Mode.SYNC_DISMISS;
                PanelView pv2 = new PanelView();
                RecordingHost h2 = new RecordingHost();
                ExternalDisplay ed2 = new ExternalDisplay(makeActivity(hdmi), pv2, h2);
                ed2.start();
                expect(ed2.activeDisplay() == null, "synchronous dismiss must leave no active display");
                expect(!h2.states.isEmpty() && "true,false,HDMI (1920x1080)".equals(h2.states.get(h2.states.size() - 1)),
                        "synchronous dismiss must not be overwritten with active=true, got " + h2.states);
                expect(h2.states.indexOf("true,true,HDMI (1920x1080)") < 0,
                        "synchronous dismiss must not report active=true afterwards: " + h2.states);

                // 3. InvalidDisplayException from show() must run dismissPresentation() cleanup.
                Presentation.nextMode = Presentation.Mode.THROW_INVALID_DISPLAY;
                PanelView pv3 = new PanelView();
                RecordingHost h3 = new RecordingHost();
                ExternalDisplay ed3 = new ExternalDisplay(makeActivity(hdmi), pv3, h3);
                ed3.start();
                expect(ed3.activeDisplay() == null, "failed show must leave no active display");
                expect(pv3.surfaceEvents.equals(java.util.Arrays.asList("null:0x0")),
                        "failed show must invoke dismissPresentation cleanup, got " + pv3.surfaceEvents);
                expect(h3.focus.equals(java.util.Arrays.asList(Boolean.FALSE)),
                        "failed show must reset focus, got " + h3.focus);
                expect(h3.states.equals(java.util.Arrays.asList("false,false,")),
                        "failed show must notify unavailable, got " + h3.states);

                // 4. Normal show followed by external dismiss transitions cleanly without re-entry issues.
                Presentation.nextMode = Presentation.Mode.NORMAL;
                PanelView pv4 = new PanelView();
                RecordingHost h4 = new RecordingHost();
                ExternalDisplay ed4 = new ExternalDisplay(makeActivity(hdmi), pv4, h4);
                ed4.start();
                expect(ed4.activeDisplay() == hdmi, "normal show must expose active display");
                Presentation.lastShown.triggerDismiss();
                expect(ed4.activeDisplay() == null, "dismiss must clear active display");
                expect("true,false,HDMI (1920x1080)".equals(h4.states.get(h4.states.size() - 1)),
                        "unexpected state after dismiss: " + h4.states);

                System.out.println("ExternalDisplayTest: ok");
            }
        }
    """))
    return files


class ExternalDisplayLifecycleTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires JDK")
    def test_sync_callbacks_and_failed_show_cleanup(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            src = root / "src"
            classes = root / "classes"
            classes.mkdir()
            java_files = create_stubs(src) + [EXTERNAL_DISPLAY]
            subprocess.run(
                ["javac", "--release", "8", "-Xlint:all", "-Xlint:-options",
                 "-encoding", "UTF-8", "-d", str(classes), *map(str, java_files)],
                check=True,
                capture_output=True,
                text=True,
            )
            res = subprocess.run(
                ["java", "-cp", str(classes), "dev.idroid.panel.ExternalDisplayTest"],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertIn("ExternalDisplayTest: ok", res.stdout)


if __name__ == "__main__":
    unittest.main()
