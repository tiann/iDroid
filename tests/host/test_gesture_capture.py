# SPDX-License-Identifier: GPL-3.0-or-later
"""Replay root edge input and reversible recovery against the production classes."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
MAIN_SOURCE = (ROOT / "app/src/dev/idroid/panel/MainActivity.java").read_text(encoding="utf-8")


def java_method(signature: str) -> str:
    start = MAIN_SOURCE.index(signature)
    opening = MAIN_SOURCE.index("{", start)
    depth = 0
    for index in range(opening, len(MAIN_SOURCE)):
        depth += {"{": 1, "}": -1}.get(MAIN_SOURCE[index], 0)
        if depth == 0:
            return MAIN_SOURCE[start:index + 1]
    raise AssertionError(signature)


STUBS = {
    "android/content/SharedPreferences.java": """package android.content;
        public interface SharedPreferences {
            boolean getBoolean(String key,boolean fallback); int getInt(String key,int fallback);
            Editor edit();
            void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l);
            void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l);
            interface Editor { Editor putBoolean(String k,boolean v); Editor putInt(String k,int v); void apply(); }
            interface OnSharedPreferenceChangeListener { void onSharedPreferenceChanged(SharedPreferences p,String k); }
        }""",
    "android/content/Context.java": """package android.content;
        public abstract class Context {
            public static final int MODE_PRIVATE=0;
            public abstract SharedPreferences getSharedPreferences(String name,int mode);
            public String getString(int id,Object... args) { return id+(args.length==0 ? "" : ":"+args[0]); }
        }""",
    "android/content/pm/ApplicationInfo.java": "package android.content.pm; public class ApplicationInfo { public String sourceDir=\"test.apk\"; }",
    "android/app/Activity.java": """package android.app;
        public abstract class Activity extends android.content.Context {
            public final android.view.Window window=new android.view.Window();
            public android.view.Window getWindow() { return window; }
            public android.content.pm.ApplicationInfo getApplicationInfo() { return new android.content.pm.ApplicationInfo(); }
        }""",
    "android/graphics/Insets.java": """package android.graphics; public class Insets {
        public final int left,top,right,bottom;
        public Insets(int left,int top,int right,int bottom) {
            this.left=left; this.top=top; this.right=right; this.bottom=bottom;
        }
    }""",
    "android/view/Window.java": """package android.view; public class Window {
        public final View decor=new View(); public View getDecorView() { return decor; }
    }""",
    "android/view/WindowInsets.java": """package android.view; public class WindowInsets {
        public android.graphics.Insets gestures=new android.graphics.Insets(20,0,20,60);
        public android.graphics.Insets mandatory=new android.graphics.Insets(0,0,0,70);
        public android.graphics.Insets getSystemGestureInsets() { return gestures; }
        public android.graphics.Insets getMandatorySystemGestureInsets() { return mandatory; }
        public int getStableInsetLeft() { return 0; } public int getStableInsetTop() { return 80; }
        public int getStableInsetRight() { return 0; } public int getStableInsetBottom() { return 0; }
    }""",
    "android/os/Looper.java": "package android.os; public class Looper { public static Looper getMainLooper() { return new Looper(); } }",
    "android/os/Build.java": "package android.os; public class Build { public static class VERSION { public static int SDK_INT=29; } }",
    "android/os/Handler.java": """package android.os;
        public class Handler {
            private final java.util.List<Runnable> queue=new java.util.ArrayList<>();
            public Handler(Looper looper) { }
            public boolean post(Runnable r) { queue.add(r); return true; }
            public boolean postDelayed(Runnable r,long delay) { return post(r); }
            public void removeCallbacks(Runnable r) { queue.removeIf(item -> item==r); }
        }""",
    "android/os/Process.java": "package android.os; public class Process { public static int myUid() { return 10000; } }",
    "android/os/Parcel.java": """package android.os;
        public class Parcel {
            public static Parcel obtain() { return new Parcel(); }
            public void unmarshall(byte[] data,int offset,int length) { }
            public void setDataPosition(int position) { } public void recycle() { }
        }""",
    "android/util/Log.java": """package android.util;
        public class Log { public static int w(String tag,String message) { return 0; }
            public static int w(String tag,String message,Throwable error) { return 0; } }
        """,
    "android/widget/Toast.java": """package android.widget;
        public class Toast {
            public static final int LENGTH_LONG=1,LENGTH_SHORT=0;
            public static final java.util.List<String> shown=new java.util.ArrayList<>(); private String text;
            public static Toast current; public boolean canceled;
            public static Toast makeText(android.content.Context c,int id,int duration) { return makeText(c,c.getString(id),duration); }
            public static Toast makeText(android.content.Context c,CharSequence text,int duration) { Toast t=new Toast(); t.text=text.toString(); return t; }
            public void show() { shown.add(text); current=this; } public void cancel() { canceled=true; }
        }""",
    "android/view/KeyEvent.java": """package android.view;
        public class KeyEvent {
            public static final int ACTION_DOWN=0,ACTION_UP=1,KEYCODE_VOLUME_UP=24,KEYCODE_VOLUME_DOWN=25;
            private final int action,key; private final long time;
            public KeyEvent(int action,int key,long time) { this.action=action; this.key=key; this.time=time; }
            public int getAction() { return action; } public int getKeyCode() { return key; }
            public int getRepeatCount() { return 0; } public boolean isCanceled() { return false; }
            public long getEventTime() { return time; }
        }""",
    "android/view/MotionEvent.java": """package android.view;
        public class MotionEvent {
            public static final int ACTION_DOWN=0,ACTION_UP=1,ACTION_MOVE=2,ACTION_CANCEL=3,ACTION_POINTER_DOWN=5,ACTION_POINTER_UP=6;
            public int action,flags; public float x,y,historyY; public long time;
            public int[] pointers={0}; public boolean recycled;
            public MotionEvent(int action,float x,float y,long time) { this.action=action; this.x=x; this.y=y; this.historyY=y-5; this.time=time; }
            public static MotionEvent obtain(MotionEvent e) {
                MotionEvent c=new MotionEvent(e.action,e.x,e.y,e.time); c.historyY=e.historyY; c.flags=e.flags; c.pointers=e.pointers.clone(); return c;
            }
            public void offsetLocation(float dx,float dy) { x+=dx; y+=dy; historyY+=dy; }
            public void setAction(int action) { this.action=action; } public int getActionMasked() { return action & 255; }
            public float getRawX() { return x; } public float getRawY() { return y; }
            public int getDeviceId() { return 3; } public long getDownTime() { return time; }
            public void recycle() { if(recycled) throw new AssertionError("double recycle"); recycled=true; }
            public static final Creator CREATOR=new Creator();
            public static class Creator { public MotionEvent createFromParcel(android.os.Parcel p) { throw new AssertionError("not used"); } }
        }""",
    "android/view/View.java": """package android.view;
        public class View {
            public int left,top,width=1000,height=2000;
            public WindowInsets insets=new WindowInsets();
            public WindowInsets getRootWindowInsets() { return insets; }
            public int getWidth() { return width; } public int getHeight() { return height; }
            public void getLocationOnScreen(int[] location) { location[0]=left; location[1]=top; }
            public boolean dispatchTouchEvent(MotionEvent event) { return false; }
        }""",
    "dev/idroid/panel/HostPrivilege.java": "package dev.idroid.panel; final class HostPrivilege { static boolean hasSuBinary() { return true; } }",
    "dev/idroid/panel/ExternalDisplay.java": "package dev.idroid.panel; final class ExternalDisplay { static int activityDisplayId(android.app.Activity a) { return 0; } }",
    "dev/idroid/panel/MainActivity.java": "package dev.idroid.panel; abstract class MainActivity extends android.app.Activity { void unpinIfPinned() { } }",
    "dev/idroid/panel/R.java": """package dev.idroid.panel;
        final class R { static final class string {
            static final int android_gestures_root_required=1,android_gestures_restore_progress=2,
                android_gestures_block_progress=3,android_gestures_restored=4,android_gestures_blocking=5,
                android_gestures_blocked=6,android_gestures_failed=7;
        } }""",
}

REPLAY = r"""package dev.idroid.panel;
import android.app.Activity;
import android.content.SharedPreferences;
import android.view.*;
import android.widget.Toast;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;

public final class GestureCaptureReplay {
    static void check(boolean ok,String message) { if(!ok) throw new AssertionError(message); }
    static final class Panel extends View {
        final List<MotionEvent> events=new ArrayList<>(); final List<Float> guestDownY=new ArrayList<>();
        final RimTouch rim=new RimTouch() {
            void down(int finger,long time,float x,float y) { guestDownY.add(y); }
            void delay(boolean start) { }
        };
        @Override public boolean dispatchTouchEvent(MotionEvent e) {
            events.add(MotionEvent.obtain(e));
            switch(e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: rim.begin(0,e.time,e.x,e.y,e.y>=1900 ? 2000 : e.y,24,true); break;
                case MotionEvent.ACTION_MOVE: rim.move(0,e.x,e.y); break;
                case MotionEvent.ACTION_UP: rim.up(0); break;
                case MotionEvent.ACTION_CANCEL: rim.cancel(0); break;
                default: break;
            }
            return true;
        }
    }
    static final class Content extends View {
        final Panel panel; final List<MotionEvent> events=new ArrayList<>(); boolean button,buttonGesture,accepted;
        Content(Panel panel) { this.panel=panel; }
        @Override public boolean dispatchTouchEvent(MotionEvent e) {
            events.add(MotionEvent.obtain(e));
            if(e.getActionMasked()==MotionEvent.ACTION_DOWN) { accepted=e.y>=0 && e.y<1950; buttonGesture=accepted && button; }
            if(!accepted) return false;
            if(!buttonGesture) {
                MotionEvent local=MotionEvent.obtain(e); local.offsetLocation(left-panel.left,top-panel.top);
                try { panel.dispatchTouchEvent(local); } finally { local.recycle(); }
            }
            return true;
        }
    }
    static MotionEvent event(int action,float y,long time) { return new MotionEvent(action,510,y,time); }
    static void touches() {
        Panel p=new Panel(); p.left=10; p.top=20;
        Content c=new Content(p); c.left=10; c.top=20;
        GestureTouchDispatcher d=new GestureTouchDispatcher(c,p);
        MotionEvent down=event(MotionEvent.ACTION_DOWN,2000,100); down.flags=17; down.pointers=new int[]{7};
        d.dispatch(down);
        check(down.x==510 && down.y==2000 && !down.recycled,"monitor event changed");
        check(c.events.size()==1 && p.events.size()==1,"missed edge DOWN not delivered once");
        check(p.events.get(0).x==500 && p.events.get(0).y==1980,"display-to-panel offset lost");
        MotionEvent move=event(MotionEvent.ACTION_MOVE,1500,120); move.pointers=new int[]{7,12}; move.flags=17;
        d.dispatch(move); MotionEvent received=p.events.get(1);
        check(received.pointers[1]==12 && received.flags==17 && received.time==120,"pointer metadata changed");
        check(received.historyY==1475 && move.historyY==1495,"history translation or source changed");
        d.dispatch(event(MotionEvent.ACTION_UP,1000,140));
        check(c.events.size()==1 && p.events.size()==3,"fallback lost ownership during gesture");
        check(p.guestDownY.equals(Arrays.asList(2000f)),"guest rim recognition lost");
        d.dispatch(event(MotionEvent.ACTION_MOVE,900,150)); check(p.events.size()==3,"orphaned MOVE delivered");
        c.button=true; d.dispatch(event(MotionEvent.ACTION_DOWN,500,200));
        d.dispatch(event(MotionEvent.ACTION_MOVE,600,220)); d.dispatch(event(MotionEvent.ACTION_UP,600,240));
        check(p.events.size()==3,"floating button bypassed");
        c.button=false; d.dispatch(event(MotionEvent.ACTION_DOWN,500,300)); d.dispatch(event(MotionEvent.ACTION_UP,500,320));
        check(p.events.size()==5 && p.events.get(3).y==480,"ordinary gesture duplicated or mis-translated");
        d.dispatch(event(MotionEvent.ACTION_DOWN,2000,400)); d.cancel(); d.cancel();
        check(p.events.get(p.events.size()-1).getActionMasked()==MotionEvent.ACTION_CANCEL,"fallback not canceled");
        int count=p.events.size(); d.dispatch(event(MotionEvent.ACTION_UP,1700,420)); check(p.events.size()==count,"old UP leaked");
        d.dispatch(event(MotionEvent.ACTION_DOWN,2000,500)); d.dispatch(event(MotionEvent.ACTION_POINTER_DOWN,1800,520));
        d.dispatch(event(MotionEvent.ACTION_POINTER_UP,1600,540)); d.dispatch(event(MotionEvent.ACTION_CANCEL,1600,560));
        check(p.events.get(p.events.size()-1).getActionMasked()==MotionEvent.ACTION_CANCEL,"monitor CANCEL lost");
        d.dispatch(event(MotionEvent.ACTION_DOWN,2000,600)); d.dispatch(event(MotionEvent.ACTION_DOWN,2000,620));
        check(p.events.get(p.events.size()-2).getActionMasked()==MotionEvent.ACTION_CANCEL,"new DOWN left stale target"); d.cancel();
    }
    static void reentrantCancellation() {
        Panel panel=new Panel(); final GestureTouchDispatcher[] dispatcher=new GestureTouchDispatcher[1];
        List<Integer> actions=new ArrayList<>();
        View content=new View() {
            @Override public boolean dispatchTouchEvent(MotionEvent e) {
                actions.add(e.getActionMasked());
                // A view can open Settings or lose focus synchronously, including during CANCEL.
                dispatcher[0].cancel();
                return false;
            }
        };
        dispatcher[0]=new GestureTouchDispatcher(content,panel);
        dispatcher[0].dispatch(event(MotionEvent.ACTION_DOWN,2000,700));
        dispatcher[0].dispatch(event(MotionEvent.ACTION_UP,1700,720));
        check(actions.equals(Arrays.asList(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_CANCEL)),
                "reentrant cancellation repeated or retained the target");
        check(panel.events.isEmpty(),"canceled DOWN fell back to the panel");
    }
    static final class Prefs implements SharedPreferences {
        final Map<String,Object> values=new HashMap<>(); final List<OnSharedPreferenceChangeListener> listeners=new ArrayList<>();
        public boolean getBoolean(String key,boolean fallback) { Object v=values.get(key); return v==null ? fallback : (Boolean)v; }
        public int getInt(String key,int fallback) { Object v=values.get(key); return v==null ? fallback : (Integer)v; }
        public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { listeners.add(l); }
        public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { listeners.remove(l); }
        public Editor edit() { return new Editor() {
            final Map<String,Object> pending=new HashMap<>();
            public Editor putBoolean(String key,boolean value) { pending.put(key,value); return this; }
            public Editor putInt(String key,int value) { pending.put(key,value); return this; }
            public void apply() { values.putAll(pending);
                for(String key:pending.keySet()) for(OnSharedPreferenceChangeListener l:new ArrayList<>(listeners)) l.onSharedPreferenceChanged(Prefs.this,key);
            }
        }; }
    }
    static final class Host extends Activity {
        final Prefs prefs=new Prefs(); public SharedPreferences getSharedPreferences(String name,int mode) { return prefs; }
    }
    static final class RootProcess extends java.lang.Process {
        final ByteArrayOutputStream commands=new ByteArrayOutputStream(); boolean destroyed;
        public OutputStream getOutputStream() { return commands; }
        public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
        public InputStream getErrorStream() { return getInputStream(); }
        public int waitFor() { return 0; } public int exitValue() { return 0; } public void destroy() { destroyed=true; }
    }
    // Supply an already-ready helper to exercise actual production reconciliation without su.
    static RootProcess ready(GestureBlocker blocker) throws Exception {
        RootProcess process=new RootProcess(); Class<?> type=Class.forName("dev.idroid.panel.GestureBlocker$Helper");
        Constructor<?> constructor=type.getDeclaredConstructor(java.lang.Process.class); constructor.setAccessible(true);
        Object helper=constructor.newInstance(process);
        Field f=type.getDeclaredField("ready"); f.setAccessible(true); f.setBoolean(helper,true);
        f=GestureBlocker.class.getDeclaredField("helper"); f.setAccessible(true); f.set(blocker,helper); return process;
    }
    static void applied(GestureBlocker blocker) throws Exception {
        Field h=GestureBlocker.class.getDeclaredField("helper"); h.setAccessible(true);
        Field s=GestureBlocker.class.getDeclaredField("requested"); s.setAccessible(true);
        applied(blocker,h.get(blocker),s.getInt(blocker));
    }
    static void applied(GestureBlocker blocker,Object helper,int session) throws Exception {
        Class<?> type=Class.forName("dev.idroid.panel.GestureBlocker$Helper");
        Method m=GestureBlocker.class.getDeclaredMethod("applied",type,int.class);
        m.setAccessible(true); m.invoke(blocker,helper,session);
    }
    static long time=1000;
    static void tap(GestureBlocker blocker) {
        blocker.volumeKey(new KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_VOLUME_DOWN,time));
        blocker.volumeKey(new KeyEvent(KeyEvent.ACTION_UP,KeyEvent.KEYCODE_VOLUME_DOWN,time+70)); time+=180;
    }
    static String toast() { return Toast.shown.get(Toast.shown.size()-1); }
    static int successfulToasts() { return Collections.frequency(Toast.shown,"6"); }
    static void windowOwnership() throws Exception {
        Host host=new Host(); GestureBlocker.setEnabled(host,true);
        GestureBlocker blocker=new GestureBlocker(host,() -> {},e -> {},(device,down) -> {});
        RootProcess process=ready(blocker); blocker.focus(true); applied(blocker);
        int initial=process.commands.size();
        check(!blocker.windowDown(event(MotionEvent.ACTION_DOWN,1000,100)),
                "ordinary window input authorized monitor capture");
        check(!blocker.windowDown(event(MotionEvent.ACTION_MOVE,1999,101)),
                "MOVE authorized another gesture");
        check(process.commands.size()==initial,"non-edge or non-DOWN wrote a capture command");

        View decor=host.window.decor; decor.left=10; decor.top=20;
        float[][] points={{10,1000},{1009,1000},{510,20},{510,2019}};
        for(int i=0;i<points.length;i++) {
            MotionEvent down=new MotionEvent(MotionEvent.ACTION_DOWN,points[i][0],points[i][1],200+i);
            check(blocker.windowDown(down),"window-owned system edge was not authorized");
        }
        DataInputStream commands=new DataInputStream(new ByteArrayInputStream(process.commands.toByteArray()));
        int session=commands.readInt();
        for(int i=0;i<points.length;i++) {
            check(commands.readInt()==GestureBlockProtocol.CLAIM,"missing ownership command");
            GestureBlockProtocol.Claim claim=GestureBlockProtocol.readClaim(commands);
            check(claim.session==session && claim.deviceId==3 && claim.downTime==200+i,
                    "ownership command lost gesture identity");
            check(claim.region.containsEdge(points[i][0],points[i][1])
                    && !claim.region.containsEdge(510,1000),"capture region includes ordinary input");
        }
        check(commands.available()==0,"ownership command framing changed");
        initial=process.commands.size();
        check(!blocker.windowDown(new MotionEvent(MotionEvent.ACTION_DOWN,510,2020,300)),
                "touch outside the window was authorized");
        decor.insets=null;
        check(!blocker.windowDown(event(MotionEvent.ACTION_DOWN,2019,301)),
                "unknown system edges were guessed");
        decor.insets=new WindowInsets(); decor.width=0;
        check(!blocker.windowDown(event(MotionEvent.ACTION_DOWN,2019,302)),
                "unlaid-out window authorized capture");
        check(process.commands.size()==initial,"uncertain ownership wrote a capture command");
        blocker.focus(false);
        check(!blocker.windowDown(event(MotionEvent.ACTION_DOWN,2019,303)),
                "unfocused activity authorized capture");
        blocker.stop();
    }
    static void announcements() throws Exception {
        Host host=new Host(); GestureBlocker.setEnabled(host,true);
        GestureBlocker blocker=new GestureBlocker(host,() -> {},e -> {},(device,down) -> {});
        ready(blocker); int before=successfulToasts(); blocker.focus(true);
        check(successfulToasts()==before,"capture was announced before acknowledgment");
        applied(blocker); check(successfulToasts()==before+1,"first successful capture was not announced");
        Toast first=Toast.current; applied(blocker);
        check(successfulToasts()==before+1,"duplicate acknowledgment repeated the announcement");
        Field h=GestureBlocker.class.getDeclaredField("helper"); h.setAccessible(true); Object oldHelper=h.get(blocker);
        Field s=GestureBlocker.class.getDeclaredField("requested"); s.setAccessible(true); int oldSession=s.getInt(blocker);
        blocker.focus(false); check(first.canceled,"focus loss left the success toast visible");
        applied(blocker,oldHelper,oldSession);
        check(!blocker.isBlocked() && successfulToasts()==before+1,"stale acknowledgment revived capture");
        ready(blocker); blocker.focus(true); applied(blocker);
        check(blocker.isBlocked() && successfulToasts()==before+1,"automatic reconnection announced capture again");
        blocker.stop(); blocker=new GestureBlocker(host,() -> {},e -> {},(device,down) -> {}); ready(blocker); blocker.focus(true); applied(blocker);
        check(successfulToasts()==before+1,"activity recreation announced capture again");
        GestureBlocker.setEnabled(host,false); ready(blocker); GestureBlocker.setEnabled(host,true);
        check(successfulToasts()==before+1,"explicit enable was announced before acknowledgment");
        applied(blocker); check(successfulToasts()==before+2,"explicit enable was not announced");
        blocker.stop();
    }
    static void recovery() throws Exception {
        Host host=new Host(); GestureBlocker.setEnabled(host,true);
        GestureBlocker blocker=new GestureBlocker(host,() -> {},e -> {},(device,down) -> {});
        RootProcess process=ready(blocker); blocker.focus(true); applied(blocker);
        tap(blocker); check(toast().equals("2:2"),"restore progress missing"); tap(blocker); tap(blocker);
        check(process.destroyed && !blocker.isBlocked(),"restore failed");
        check(GestureBlocker.enabled(host),"temporary restore removed Settings opt-in"); blocker.stop();
        blocker=new GestureBlocker(host,() -> {},e -> {},(device,down) -> {}); blocker.focus(true);
        check(!blocker.isBlocked(),"new activity silently resumed capture"); process=ready(blocker);
        tap(blocker); check(toast().equals("3:2"),"recreation lost reverse shortcut"); tap(blocker); tap(blocker);
        check(process.commands.size()==4 && !process.destroyed,"reverse shortcut did not request capture");
        int before=successfulToasts(); applied(blocker);
        check(successfulToasts()==before+1,"reverse shortcut did not announce successful capture");
        tap(blocker); tap(blocker); tap(blocker); check(process.destroyed && !blocker.isBlocked(),"second restore failed");
        process=ready(blocker); tap(blocker); tap(blocker); tap(blocker);
        check(process.commands.size()==4 && !process.destroyed,"second reverse shortcut failed"); applied(blocker);
        GestureBlocker.setEnabled(host,false); int count=Toast.shown.size(); tap(blocker); tap(blocker); tap(blocker);
        check(!GestureBlocker.enabled(host) && Toast.shown.size()==count,"explicit Settings off left shortcut armed"); blocker.stop();
    }
    public static void main(String[] args) throws Exception {
        touches(); reentrantCancellation(); windowOwnership(); announcements(); recovery();
        System.out.println("PASS: edge delivery, target ownership, cancellation and reversible recovery");
    }
}
"""


class GestureCaptureTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires JDK")
    def test_capture_and_recovery(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            sources = []
            for name, source in {**STUBS, "dev/idroid/panel/GestureCaptureReplay.java": REPLAY}.items():
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("// SPDX-License-Identifier: GPL-3.0-or-later\n" + source, encoding="utf-8")
                sources.append(str(path))
            for name in ("GestureTouchDispatcher", "GestureBlocker", "GestureBlockProtocol", "GestureToggleKeys", "RimTouch"):
                sources.append(str(ROOT / "app/src/dev/idroid/panel" / (name + ".java")))
            subprocess.run(["javac", "--release", "8", "-encoding", "UTF-8", "-d", str(root), *sources], check=True, timeout=30)
            subprocess.run(["java", "-cp", str(root), "dev.idroid.panel.GestureCaptureReplay"], check=True, timeout=10)

    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires JDK")
    def test_window_capture_records_real_user_interaction_once(self):
        dispatch = java_method("public boolean dispatchTouchEvent(MotionEvent e)")
        interaction = java_method("public void onUserInteraction()")
        harness = r"""package dev.idroid.panel;
import android.view.MotionEvent;

class ActivityBase {
    int inheritedInteractions;
    public void onUserInteraction() { inheritedInteractions++; }
}
final class GestureBlocker {
    int claims;
    boolean windowDown(MotionEvent event) { claims++; return event.edge; }
}
final class GestureTouchStream {
    int windows,monitors;
    boolean lastMonitorExpected;
    void window(MotionEvent event,boolean monitorExpected) { windows++; lastMonitorExpected=monitorExpected; }
    void monitor(MotionEvent event) { monitors++; }
}
final class GestureBlockProtocol {
    static boolean capturesSource(int source) { return source==MotionEvent.SOURCE_TOUCHSCREEN; }
}
public final class GestureInteractionReplay extends ActivityBase {
    final GestureBlocker gestureBlocker=new GestureBlocker();
    final GestureTouchStream capturedStream=new GestureTouchStream();
    final Bluetooth bluetooth=new Bluetooth();
    static final class Bluetooth { int inputs; void input() { inputs++; } }
    boolean androidGesturesBlocked() { return true; }
    boolean dispatchGuestTouch(MotionEvent event) { throw new AssertionError("capture did not consume the window event"); }
METHODS
    static void check(boolean ok,String message) { if(!ok) throw new AssertionError(message); }
    public static void main(String[] args) {
        GestureInteractionReplay activity=new GestureInteractionReplay();
        MotionEvent down=new MotionEvent(MotionEvent.ACTION_DOWN,true);
        check(activity.dispatchTouchEvent(down),"captured DOWN was not consumed");
        check(activity.bluetooth.inputs==1 && activity.inheritedInteractions==1,
                "the real captured DOWN did not notify Activity interaction exactly once");
        activity.capturedStream.monitor(down);
        check(activity.bluetooth.inputs==1,"the monitor copy repeated the interaction callback");
        activity.dispatchTouchEvent(new MotionEvent(MotionEvent.ACTION_MOVE));
        activity.dispatchTouchEvent(new MotionEvent(MotionEvent.ACTION_UP));
        check(activity.bluetooth.inputs==1,"a non-DOWN capture repeated the interaction callback");
        activity.dispatchTouchEvent(new MotionEvent(MotionEvent.ACTION_DOWN));
        check(activity.bluetooth.inputs==2 && activity.inheritedInteractions==2,
                "a later ordinary touch did not refresh the interaction record");
        check(activity.gestureBlocker.claims==4 && activity.capturedStream.windows==4
                && activity.capturedStream.monitors==1 && !activity.capturedStream.lastMonitorExpected,
                "captured events did not stay on the real Activity window path");
    }
}
"""
        harness = harness.replace("METHODS", dispatch + "\n" + interaction)
        motion_event = """package android.view;
            public final class MotionEvent {
                public static final int ACTION_DOWN=0,ACTION_UP=1,ACTION_MOVE=2,SOURCE_TOUCHSCREEN=0x1002;
                private final int action; public final boolean edge;
                public MotionEvent(int action) { this(action,false); }
                public MotionEvent(int action,boolean edge) { this.action=action; this.edge=edge; }
                public int getActionMasked() { return action; }
                public int getSource() { return SOURCE_TOUCHSCREEN; }
            }"""
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            paths = [("android/view/MotionEvent.java", motion_event),
                     ("dev/idroid/panel/GestureInteractionReplay.java", harness)]
            sources = []
            for name, source in paths:
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("// SPDX-License-Identifier: GPL-3.0-or-later\n" + source, encoding="utf-8")
                sources.append(str(path))
            subprocess.run(["javac", "--release", "8", "-encoding", "UTF-8", "-d", str(root), *sources],
                           check=True, timeout=30)
            subprocess.run(["java", "-cp", str(root), "dev.idroid.panel.GestureInteractionReplay"],
                           check=True, timeout=10)


if __name__ == "__main__":
    unittest.main()
