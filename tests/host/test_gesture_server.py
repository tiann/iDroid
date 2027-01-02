# SPDX-License-Identifier: GPL-3.0-or-later
"""Replay edge ownership grants, overlay pass-through, bounded buffering and policy cleanup."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
STUBS = {
    "android/annotation/SuppressLint.java": "package android.annotation; public @interface SuppressLint { String[] value(); }",
    "android/os/IBinder.java": "package android.os; public interface IBinder { }",
    "android/os/Binder.java": "package android.os; public class Binder implements IBinder { }",
    "android/os/ServiceManager.java": """package android.os;
        public class ServiceManager {
            public static IBinder getService(String name) { return "statusbar".equals(name) ? new Binder() : null; }
        }""",
    "android/os/Looper.java": """package android.os; public class Looper {
        private static final Looper MAIN=new Looper();
        public static Looper myLooper() { return MAIN; }
        public static void prepareMainLooper() { } public static void loop() { }
    }""",
    "android/os/Handler.java": """package android.os; public class Handler {
        public Handler(Looper looper) { } public boolean post(Runnable work) { work.run(); return true; }
    }""",
    "android/os/SystemClock.java": """package android.os; public class SystemClock {
        public static long uptimeMillis() { return System.nanoTime()/1000000; }
        public static void sleep(long time) { throw new AssertionError("watchdog is outside this replay"); }
    }""",
    "android/os/Process.java": """package android.os; public class Process {
        public static final int THREAD_PRIORITY_DISPLAY=-4; public static void setThreadPriority(int priority) { }
    }""",
    "android/system/Os.java": "package android.system; public class Os { public static int getuid() { return 0; } }",
    "org/lsposed/hiddenapibypass/HiddenApiBypass.java": """package org.lsposed.hiddenapibypass;
        public class HiddenApiBypass { public static boolean addHiddenApiExemptions(String... names) { return true; } }""",
    "android/os/Parcel.java": """package android.os; public class Parcel {
        public static int live; public byte[] bytes; private boolean recycled;
        public static Parcel obtain() { live++; return new Parcel(); }
        public byte[] marshall() { return bytes.clone(); }
        public void recycle() { if(recycled) throw new AssertionError("double recycle"); recycled=true; live--; }
    }""",
    "android/app/StatusBarManager.java": """package android.app;
        // Public constant values from AOSP StatusBarManager/View. No framework implementation.
        public class StatusBarManager {
            public static final int DISABLE_EXPAND=0x00010000, DISABLE_NOTIFICATION_ICONS=0x00020000,
                DISABLE_NOTIFICATION_ALERTS=0x00040000, DISABLE_SYSTEM_INFO=0x00100000, DISABLE_HOME=0x00200000,
                DISABLE_BACK=0x00400000, DISABLE_CLOCK=0x00800000, DISABLE_RECENT=0x01000000, DISABLE_SEARCH=0x02000000,
                DISABLE2_QUICK_SETTINGS=1, DISABLE2_SYSTEM_ICONS=2, DISABLE2_NOTIFICATION_SHADE=4;
        }""",
    "com/android/internal/statusbar/IStatusBarService.java": """package com.android.internal.statusbar;
        import android.os.IBinder; import java.util.*;
        public interface IStatusBarService {
            void disableForUser(int flags,IBinder token,String pkg,int user);
            void disable2ForUser(int flags,IBinder token,String pkg,int user);
            class Stub { public static IStatusBarService asInterface(IBinder binder) { return Service.INSTANCE; } }
            class Service implements IStatusBarService {
                public static final Service INSTANCE=new Service();
                public final Map<IBinder,Integer> first=new HashMap<>(),second=new HashMap<>();
                public IBinder helperToken; public int helperUser;
                private void put(Map<IBinder,Integer> values,int flags,IBinder token,String pkg,int user) {
                    if("dev.idroid.panel".equals(pkg)) {
                        if(helperToken!=null && (helperToken!=token || helperUser!=user))
                            throw new AssertionError("restriction owner changed");
                        helperToken=token; helperUser=user;
                    }
                    if(flags==0) values.remove(token); else values.put(token,flags);
                }
                public void disableForUser(int flags,IBinder token,String pkg,int user) { put(first,flags,token,pkg,user); }
                public void disable2ForUser(int flags,IBinder token,String pkg,int user) { put(second,flags,token,pkg,user); }
                public int flags() { int flags=0; for(int value:first.values()) flags|=value; return flags; }
            }
        }""",
    "android/view/InputEvent.java": """package android.view; public class InputEvent {
        private final int source; public InputEvent(int source) { this.source=source; }
        public int getSource() { return source; }
    }""",
    "android/view/MotionEvent.java": """package android.view;
        public class MotionEvent extends InputEvent {
            public static final int ACTION_DOWN=0,ACTION_UP=1,ACTION_MOVE=2,ACTION_CANCEL=3,ACTION_POINTER_DOWN=5,ACTION_POINTER_UP=6;
            public static int live;
            public int action; public final int pointers,serial,device; public final long began; public final float x,y;
            private boolean owned,recycled;
            public MotionEvent(int source,int action,int pointers,int serial,int device,long began,float x,float y) {
                super(source); this.action=action; this.pointers=pointers; this.serial=serial;
                this.device=device; this.began=began; this.x=x; this.y=y;
            }
            public int getActionMasked() { return action & 255; }
            public int getDeviceId() { return device; } public long getDownTime() { return began; }
            public long getEventTime() { return serial; }
            public int getPointerCount() { return pointers; }
            public float getRawX() { return x; } public float getRawY() { return y; }
            public float getX() { return x; } public float getY() { return y; }
            public int getHistorySize() { return 0; } public long getHistoricalEventTime(int index) { throw new IndexOutOfBoundsException(); }
            public void offsetLocation(float dx,float dy) { }
            public void setAction(int value) { action=value; }
            public static MotionEvent obtain(MotionEvent event) {
                MotionEvent copy=new MotionEvent(event.getSource(),event.action,event.pointers,event.serial,
                        event.device,event.began,event.x,event.y); copy.owned=true; live++; return copy;
            }
            public static MotionEvent obtainNoHistory(MotionEvent event) { return obtain(event); }
            public void recycle() {
                if(!owned || recycled) throw new AssertionError("unowned or double event recycle");
                recycled=true; live--;
            }
            public void writeToParcel(android.os.Parcel parcel,int flags) {
                parcel.bytes=java.nio.ByteBuffer.allocate(36).putInt(getSource()).putInt(action).putInt(pointers)
                        .putInt(serial).putInt(device).putLong(began).putFloat(x).putFloat(y).array();
            }
        }""",
    "android/view/InputChannel.java": """package android.view; public class InputChannel { public InputEventReceiver receiver; }""",
    "android/view/InputEventReceiver.java": """package android.view;
        public abstract class InputEventReceiver {
            public boolean disposed; public int finished,handled; private final InputChannel channel;
            public InputEventReceiver(InputChannel channel,android.os.Looper looper) { this.channel=channel; channel.receiver=this; }
            public abstract void onInputEvent(InputEvent event);
            public void finishInputEvent(InputEvent event,boolean handled) { finished++; if(handled) this.handled++; }
            public void dispose() { disposed=true; channel.receiver=null; }
        }""",
    "android/view/InputMonitor.java": """package android.view;
        public class InputMonitor {
            public final InputChannel channel=new InputChannel(); public boolean disposed; public int pilfers;
            public InputChannel getInputChannel() { return channel; }
            public void pilferPointers() { if(disposed) throw new AssertionError("disposed monitor"); pilfers++; }
            public void dispose() { disposed=true; }
            public void emit(InputEvent event) {
                if(disposed || channel.receiver==null) throw new AssertionError("inactive input channel");
                channel.receiver.onInputEvent(event);
            }
            public void bottomGesture(MotionEvent... events) {
                // Recorded ROM contract: disabled Home/Recents redirects DOWN to the app
                // and cancels ordinary SPY monitors before their pilfer request runs.
                int flags=com.android.internal.statusbar.IStatusBarService.Service.INSTANCE.flags();
                if((flags & (android.app.StatusBarManager.DISABLE_HOME | android.app.StatusBarManager.DISABLE_RECENT))!=0) {
                    emit(events[0]);
                    MotionEvent first=events[0];
                    emit(new MotionEvent(first.getSource(),MotionEvent.ACTION_CANCEL,1,-1,
                            first.device,first.began,first.x,first.y));
                } else { for(MotionEvent event:events) emit(event); }
            }
        }""",
    "android/hardware/input/InputManagerGlobal.java": """package android.hardware.input;
        public class InputManagerGlobal {
            private static final InputManagerGlobal INSTANCE=new InputManagerGlobal();
            public static android.view.InputMonitor latest; public static int display;
            public static InputManagerGlobal getInstance() { return INSTANCE; }
            public android.view.InputMonitor monitorGestureInput(String name,int displayId) {
                if(!"iDroid gestures".equals(name)) throw new AssertionError("monitor name changed");
                display=displayId; latest=new android.view.InputMonitor(); return latest;
            }
        }""",
}

REPLAY = r"""package dev.idroid.panel;
import android.app.StatusBarManager;
import android.hardware.input.InputManagerGlobal;
import android.os.*;
import android.view.*;
import com.android.internal.statusbar.IStatusBarService.Service;
import java.io.*;
import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.ArrayList;

public final class GestureServerReplay {
    static final int TOUCH=0x1002,STYLUS=0x4002,MOUSE=0x2002;
    static final ByteArrayOutputStream output=new ByteArrayOutputStream();
    static final GestureBlockProtocol.Region EDGE=new GestureBlockProtocol.Region(0,0,100,200,5,10,5,10);
    static void check(boolean ok,String message) { if(!ok) throw new AssertionError(message); }
    static void session(Object helper,int session) throws Exception {
        Method method=GestureBlockServer.class.getDeclaredMethod("setSession",int.class);
        method.setAccessible(true); method.invoke(helper,session);
        DataInputStream input=input();
        check(input.readInt()==GestureBlockProtocol.APPLIED && input.readInt()==session && input.available()==0,
                "capture acknowledgment did not match the requested session"); output.reset();
    }
    static void claim(Object helper,int session,int device,long began) throws Exception {
        Method method=GestureBlockServer.class.getDeclaredMethod("claim",GestureBlockProtocol.Claim.class);
        method.setAccessible(true);
        method.invoke(helper,new GestureBlockProtocol.Claim(session,device,began,EDGE));
    }
    static DataInputStream input() { return new DataInputStream(new ByteArrayInputStream(output.toByteArray())); }
    static void frames(int session,MotionEvent... expected) throws Exception {
        DataInputStream input=input();
        for(MotionEvent event:expected) {
            check(input.readInt()==GestureBlockProtocol.MOTION && input.readInt()==session,
                    "touch used the wrong session");
            byte[] parcel=GestureBlockProtocol.readEvent(input);
            check(parcel.length==36,"event parcel was changed");
            ByteBuffer data=ByteBuffer.wrap(parcel);
            check(data.getInt()==event.getSource() && data.getInt()==event.action
                    && data.getInt()==event.pointers && data.getInt()==event.serial
                    && data.getInt()==event.device && data.getLong()==event.began
                    && data.getFloat()==event.x && data.getFloat()==event.y,
                    "touch was canceled, reordered, duplicated or lost metadata");
        }
        check(input.available()==0,"unexpected extra touch event");
        check(Parcel.live==0,"event parcel leaked"); output.reset();
    }
    static void unavailable(int session,int device,long began) throws Exception {
        unavailable(session,device,began,1);
    }
    static void unavailable(int session,int device,long firstDownTime,int count) throws Exception {
        DataInputStream input=input();
        for(int index=0;index<count;index++)
            check(input.readInt()==GestureBlockProtocol.UNCAPTURED && input.readInt()==session
                    && input.readInt()==device && input.readLong()==firstDownTime+index,
                    "the missing monitor copies were not identified in order");
        check(input.available()==0,"unexpected extra uncaptured gesture notification");
        output.reset();
    }
    static MotionEvent event(int source,int action,int pointers,int serial,int device,long began,float x,float y) {
        return new MotionEvent(source,action,pointers,serial,device,began,x,y);
    }
    static MotionEvent[] gesture(int source,long began,float x,float y) {
        return new MotionEvent[]{event(source,0,1,1,1,began,x,y),event(source,2,1,2,1,began,x,y),
                event(source,5,2,3,1,began,x,y),event(source,2,2,4,1,began,x,y),
                event(source,6,2,5,1,began,x,y),event(source,1,1,6,1,began,x,y)};
    }
    static void emit(InputMonitor monitor,MotionEvent... events) { for(MotionEvent event:events) monitor.emit(event); }
    static void policy(Service bar) {
        int first=bar.first.get(bar.helperToken);
        check((first&StatusBarManager.DISABLE_EXPAND)!=0,"notification expansion was left enabled");
        check((first&StatusBarManager.DISABLE_NOTIFICATION_ALERTS)==0,"gesture capture muted Android notifications");
        int shades=StatusBarManager.DISABLE2_QUICK_SETTINGS | StatusBarManager.DISABLE2_NOTIFICATION_SHADE;
        check((bar.second.get(bar.helperToken)&shades)==shades,"control center restrictions were lost");
        int navigation=StatusBarManager.DISABLE_HOME | StatusBarManager.DISABLE_RECENT;
        check((first&navigation)==navigation,"Home/Recents can escape a delayed pilfer");
    }
    static void regionAndWire() throws Exception {
        check(EDGE.containsEdge(0,50) && EDGE.containsEdge(50,199) && !EDGE.containsEdge(50,50),
                "ordinary panel touch entered the gesture edges");
        check(!EDGE.containsEdge(-1,50) && !EDGE.containsEdge(100,50) && !EDGE.containsEdge(Float.NaN,50)
                && !EDGE.containsEdge(Float.POSITIVE_INFINITY,50),"invalid coordinates entered an edge");
        check(!new GestureBlockProtocol.Region(0,0,100,200,0,0,0,0).containsEdge(0,0),
                "unknown insets granted the entire display");
        check(!new GestureBlockProtocol.Region(0,0,100,200,100,0,0,0).containsEdge(50,50),
                "oversized insets granted the entire display");
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        GestureBlockProtocol.writeClaim(new DataOutputStream(bytes),new GestureBlockProtocol.Claim(7,-1,123,EDGE));
        DataInputStream input=new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
        check(input.readInt()==GestureBlockProtocol.CLAIM,"claim command lost");
        GestureBlockProtocol.Claim decoded=GestureBlockProtocol.readClaim(input);
        check(decoded.session==7 && decoded.deviceId==-1 && decoded.downTime==123 && input.available()==0
                && decoded.region.containsEdge(50,199) && !decoded.region.containsEdge(50,50),"claim payload changed");
        try {
            GestureBlockProtocol.readClaim(new DataInputStream(new ByteArrayInputStream(new byte[3])));
            throw new AssertionError("truncated claim accepted");
        } catch(EOFException expected) { }
    }
    public static void main(String[] args) throws Exception {
        regionAndWire();
        Service bar=Service.INSTANCE; IBinder other=new Binder();
        bar.disableForUser(StatusBarManager.DISABLE_NOTIFICATION_ALERTS,other,"other.owner",10);
        PrintStream console=System.out; Object helper;
        try {
            System.setOut(new PrintStream(output));
            Constructor<?> constructor=GestureBlockServer.class.getDeclaredConstructor(int.class,int.class);
            constructor.setAccessible(true); helper=constructor.newInstance(10,3);
        } finally { System.setOut(console); }
        session(helper,7);
        InputMonitor first=InputManagerGlobal.latest; InputEventReceiver receiver=first.channel.receiver;
        check(InputManagerGlobal.display==3 && bar.helperUser==10,"wrong display or Android user"); policy(bar);
        first.emit(event(TOUCH,MotionEvent.ACTION_MOVE,1,0,1,1,50,50));
        first.emit(event(MOUSE,MotionEvent.ACTION_DOWN,1,0,1,1,0,0));
        check(output.size()==0 && first.pilfers==0 && receiver.finished==2 && receiver.handled==0,
                "orphaned moves or mouse input were captured");

        // A touchable, non-focusable overlay produces no Activity-window claim, even
        // when it covers a system edge. A spy must neither cancel it nor click iOS.
        emit(first,gesture(TOUCH,10,50,50));
        emit(first,gesture(TOUCH,20,0,50));
        check(output.size()==0 && first.pilfers==0 && receiver.handled==0,
                "a non-focusable overlay lost its ordinary or edge touch");
        claim(helper,7,1,10); unavailable(7,1,10);
        check(first.pilfers==0,"a center-window claim was treated as an edge");

        claim(helper,7,1,30);
        MotionEvent[] bottom=gesture(TOUCH,30,50,199);
        first.bottomGesture(bottom);
        frames(7,bottom[0],event(TOUCH,MotionEvent.ACTION_CANCEL,1,-1,1,30,50,199));
        check(first.pilfers==1,"matching early claim did not pilfer once on DOWN");
        claim(helper,7,1,40);
        MotionEvent[] retained=gesture(STYLUS,40,0,50); emit(first,retained); frames(7,retained);
        check(first.pilfers==2,"new pointers caused additional ownership requests");

        MotionEvent[] late=gesture(TOUCH,50,0,50); emit(first,late); frames(7);
        claim(helper,7,1,50); frames(7,late);
        check(first.pilfers==2,"a completed late claim tried to steal current input");
        MotionEvent[] active=gesture(TOUCH,60,0,50);
        emit(first,active[0],active[1]); frames(7);
        claim(helper,7,1,60); frames(7,active[0],active[1]);
        check(first.pilfers==2,"a late claim pilfered outside the matching input callback");
        MotionEvent liveMove=event(TOUCH,2,1,20,1,60,0,50);
        first.emit(liveMove); frames(7,liveMove);
        check(first.pilfers==3,"a late live claim did not pilfer on the next matching MOVE");
        emit(first,active[2],active[3],active[4],active[5]);
        frames(7,active[2],active[3],active[4],active[5]);
        check(first.pilfers==3,"a late live claim did not pilfer once on the next matching callback");

        first.emit(event(TOUCH,0,1,1,1,70,0,50));
        first.emit(event(TOUCH,0,1,1,1,80,0,50)); unavailable(7,1,70);
        claim(helper,7,1,70); unavailable(7,1,70);
        check(first.pilfers==3,"a stale old claim stole the newer overlay touch");
        claim(helper,7,1,80); frames(7,event(TOUCH,0,1,1,1,80,0,50));
        first.emit(event(TOUCH,1,1,2,1,80,0,50)); frames(7,event(TOUCH,1,1,2,1,80,0,50));
        claim(helper,6,1,90);
        MotionEvent[] wrongSession=gesture(TOUCH,90,0,50); emit(first,wrongSession); frames(7);
        check(first.pilfers==3,"old session authorized new input");
        claim(helper,7,2,95);
        MotionEvent[] otherDevice=gesture(TOUCH,95,0,50); emit(first,otherDevice); frames(7);
        check(first.pilfers==3,"another device's grant authorized an overlay");

        session(helper,8);
        InputMonitor second=InputManagerGlobal.latest;
        check(first.disposed && receiver.disposed && second!=first,"session replacement leaked its input channel");
        check(MotionEvent.live==0,"session replacement leaked buffered input"); policy(bar);
        for(int i=0;i<33;i++) claim(helper,8,1,100+i);
        unavailable(8,1,100);
        session(helper,9);
        InputMonitor third=InputManagerGlobal.latest;
        third.emit(event(TOUCH,0,1,1,1,200,0,50));
        for(int i=0;i<256;i++) third.emit(event(TOUCH,i%2==0?5:6,2,2+i,1,200,0,50));
        unavailable(9,1,200);
        check(third.pilfers==0 && MotionEvent.live==0,"overflow captured or leaked unowned input");

        MotionEvent down=event(TOUCH,0,1,1,1,300,0,50),last=null; third.emit(down);
        for(int i=0;i<500;i++) { last=event(TOUCH,2,1,2+i,1,300,0,50); third.emit(last); }
        MotionEvent up=event(TOUCH,1,1,502,1,300,0,50); third.emit(up);
        claim(helper,9,1,300); frames(9,down,last,up);
        check(third.pilfers==0 && MotionEvent.live==0,"coalesced late input was stolen or leaked");

        session(helper,10);
        InputMonitor protectedMonitor=InputManagerGlobal.latest;
        claim(helper,10,1,400);
        MotionEvent protectedDown=event(TOUCH,0,1,1,1,400,0,50);
        protectedMonitor.emit(protectedDown); frames(10,protectedDown);
        // Neither a flood of claim-only identities nor buffered samples from another
        // device may evict the active owned gesture and lose its eventual UP.
        for(int i=0;i<33;i++) {
            claim(helper,10,2,500+i);
            if(i>=31) unavailable(10,2,500+i-31);
        }
        protectedMonitor.emit(event(TOUCH,0,1,1,2,600,0,50)); unavailable(10,2,502,31);
        for(int i=0;i<256;i++) protectedMonitor.emit(event(TOUCH,i%2==0?5:6,2,2+i,2,600,0,50));
        unavailable(10,2,600);
        check(protectedMonitor.pilfers==1 && MotionEvent.live==1,"overflow discarded or claimed an owned gesture");
        MotionEvent protectedUp=event(TOUCH,1,1,2,1,400,0,50);
        protectedMonitor.emit(protectedUp); frames(10,protectedUp);
        check(protectedMonitor.pilfers==1 && MotionEvent.live==0,"owned UP was lost after another device overflowed");

        session(helper,11);
        InputMonitor fullMonitor=InputManagerGlobal.latest;
        for(int device=1;device<=32;device++) {
            claim(helper,11,device,700+device);
            MotionEvent owned=event(TOUCH,0,1,1,device,700+device,0,50);
            fullMonitor.emit(owned); frames(11,owned);
        }
        claim(helper,11,33,800); unavailable(11,33,800);
        fullMonitor.emit(event(TOUCH,0,1,1,33,800,0,50)); unavailable(11,33,800);
        fullMonitor.emit(event(TOUCH,1,1,2,33,800,0,50)); frames(11);
        check(fullMonitor.pilfers==32 && MotionEvent.live==32,"a full owned set was evicted for new input");
        for(int device=1;device<=32;device++) {
            MotionEvent ended=event(TOUCH,1,1,2,device,700+device,0,50);
            fullMonitor.emit(ended); frames(11,ended);
        }
        check(fullMonitor.pilfers==32 && MotionEvent.live==0,"a full owned set lost terminal events or leaked input");

        session(helper,12);
        InputMonitor concurrent=InputManagerGlobal.latest;
        concurrent.emit(event(TOUCH,0,1,1,2,900,50,50));
        claim(helper,12,1,901);
        MotionEvent owned=event(TOUCH,0,1,1,1,901,0,50);
        concurrent.emit(owned); frames(12,owned);
        check(concurrent.pilfers==0,"one authorized device stole another device's overlay touch");
        for(int i=0;i<31;i++) claim(helper,12,3,1000+i);
        unavailable(12,2,900);
        MotionEvent ownedMove=event(TOUCH,2,1,2,1,901,0,51);
        concurrent.emit(ownedMove); frames(12,ownedMove);
        check(concurrent.pilfers==0,"evicting an unowned sample erased the live-device guard");
        concurrent.emit(event(TOUCH,1,1,2,2,900,50,50)); frames(12);
        concurrent.emit(ownedMove); frames(12,ownedMove);
        check(concurrent.pilfers==1,"ending the overlay touch did not allow safe ownership");
        MotionEvent ownedUp=event(TOUCH,1,1,3,1,901,0,51);
        concurrent.emit(ownedUp); frames(12,ownedUp);

        session(helper,13);
        InputMonitor settled=InputManagerGlobal.latest;
        settled.emit(event(TOUCH,0,1,1,2,950,50,50));
        settled.emit(event(TOUCH,1,1,2,2,950,50,50));
        claim(helper,13,3,951);
        claim(helper,13,1,960);
        owned=event(TOUCH,0,1,1,1,960,0,50);
        settled.emit(owned); frames(13,owned);
        check(settled.pilfers==1,"ended samples or claim-only identities blocked safe ownership");

        session(helper,14);
        InputMonitor mouseOverlay=InputManagerGlobal.latest;
        mouseOverlay.emit(event(MOUSE,0,1,1,2,1000,50,50));
        claim(helper,14,1,1001);
        owned=event(TOUCH,0,1,1,1,1001,0,50);
        mouseOverlay.emit(owned); frames(14,owned);
        check(mouseOverlay.pilfers==0,"source filtering hid a mouse overlay from the ownership guard");
        mouseOverlay.emit(event(MOUSE,1,1,2,2,1000,50,50)); frames(14);
        ownedMove=event(TOUCH,2,1,2,1,1001,0,51);
        mouseOverlay.emit(ownedMove); frames(14,ownedMove);
        check(mouseOverlay.pilfers==1,"mouse release did not restore safe ownership");

        session(helper,15);
        InputMonitor tooManyDevices=InputManagerGlobal.latest;
        for(int device=1;device<=33;device++)
            tooManyDevices.emit(event(TOUCH,0,1,1,device,1200+device,0,50));
        unavailable(15,1,1201);
        claim(helper,15,33,1233);
        frames(15,event(TOUCH,0,1,1,33,1233,0,50));
        for(int device=1;device<=32;device++)
            tooManyDevices.emit(event(TOUCH,1,1,2,device,1200+device,0,50));
        frames(15);
        ownedMove=event(TOUCH,2,1,2,33,1233,0,51);
        tooManyDevices.emit(ownedMove); frames(15,ownedMove);
        check(tooManyDevices.pilfers==0,"device tracking overflow granted unverifiable ownership");
        session(helper,16);
        InputMonitor fresh=InputManagerGlobal.latest;
        claim(helper,16,1,1300);
        owned=event(TOUCH,0,1,1,1,1300,0,50);
        fresh.emit(owned); frames(16,owned);
        check(fresh.pilfers==1,"a new session retained the old tracking-overflow guard");

        session(helper,17);
        InputMonitor missingDown=InputManagerGlobal.latest;
        List<MotionEvent> guest=new ArrayList<>();
        GestureTouchStream stream=new GestureTouchStream(event->guest.add(MotionEvent.obtain(event)));
        claim(helper,17,1,1400);  // the window claim arrives, but this monitor misses its DOWN
        claim(helper,17,1,1600);  // a future preclaim must survive an earlier monitor DOWN
        stream.window(event(TOUCH,0,1,1,1,1400,0,50),true);
        stream.window(event(TOUCH,3,1,2,1,1400,0,50),false);
        stream.window(event(TOUCH,0,1,3,1,1500,50,50),false);
        stream.window(event(TOUCH,1,1,4,1,1500,50,50),false);
        check(guest.size()==1 && guest.get(0).getActionMasked()==MotionEvent.ACTION_DOWN,
                "a missing monitor DOWN did not hold the later window click in queue order");
        missingDown.emit(event(TOUCH,0,1,5,1,1500,50,50));
        unavailable(17,1,1400);
        stream.monitorUnavailable(1,1400);
        check(guest.size()==4 && guest.get(1).getActionMasked()==MotionEvent.ACTION_CANCEL
                && guest.get(2).getActionMasked()==MotionEvent.ACTION_DOWN
                && guest.get(3).getActionMasked()==MotionEvent.ACTION_UP
                && guest.get(2).getDownTime()==1500 && guest.get(3).getDownTime()==1500,
                "the old claim did not release the queued ordinary window click");
        missingDown.emit(event(TOUCH,1,1,6,1,1500,50,50));
        MotionEvent futureDown=event(TOUCH,0,1,7,1,1600,0,50);
        MotionEvent futureUp=event(TOUCH,1,1,8,1,1600,0,50);
        missingDown.emit(futureDown); frames(17,futureDown);
        missingDown.emit(futureUp); frames(17,futureUp);
        check(missingDown.pilfers==1,"the earlier monitor DOWN discarded a future window claim");
        stream.cancel();
        for(MotionEvent sample:guest) sample.recycle();

        session(helper,0);
        check(second.disposed && third.disposed && protectedMonitor.disposed && fullMonitor.disposed
                && concurrent.disposed && settled.disposed && mouseOverlay.disposed && tooManyDevices.disposed
                && fresh.disposed && missingDown.disposed && fresh.channel.receiver==null
                && missingDown.channel.receiver==null,"restoring navigation left capture alive");
        check(!bar.first.containsKey(bar.helperToken) && !bar.second.containsKey(bar.helperToken),
                "restoring navigation retained this helper's restrictions");
        check(bar.first.size()==1 && bar.first.get(other)==StatusBarManager.DISABLE_NOTIFICATION_ALERTS,
                "restoring navigation changed another owner's restrictions");
        session(helper,0);
        check(Parcel.live==0 && MotionEvent.live==0,"session cleanup leaked event parcels or samples");
        System.out.println("PASS: edge ownership, overlay pass-through, late claims, buffering and restriction cleanup");
    }
}
"""


class GestureServerTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires JDK")
    def test_capture_policy_and_lifecycle(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            sources = []
            for name, source in {**STUBS, "dev/idroid/panel/GestureServerReplay.java": REPLAY}.items():
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("// SPDX-License-Identifier: GPL-3.0-or-later\n" + source, encoding="utf-8")
                sources.append(str(path))
            for name in ("GestureBlockServer", "GestureBlockProtocol", "GestureTouchStream"):
                sources.append(str(ROOT / "app/src/dev/idroid/panel" / (name + ".java")))
            subprocess.run(["javac", "--release", "8", "-encoding", "UTF-8", "-d", str(root), *sources],
                           check=True, timeout=30)
            subprocess.run(["java", "-cp", str(root), "dev.idroid.panel.GestureServerReplay"],
                           check=True, timeout=10)


if __name__ == "__main__":
    unittest.main()
