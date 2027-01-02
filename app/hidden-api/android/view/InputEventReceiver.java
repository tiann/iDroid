// SPDX-License-Identifier: GPL-3.0-or-later

package android.view;

import android.os.Looper;

/** Compile-only signatures from AOSP core/java/android/view/InputEventReceiver.java. */
public abstract class InputEventReceiver {
    public InputEventReceiver(InputChannel channel, Looper looper) { }
    public void onInputEvent(InputEvent event) { throw new RuntimeException("Stub!"); }
    public final void finishInputEvent(InputEvent event, boolean handled) { throw new RuntimeException("Stub!"); }
    public void dispose() { throw new RuntimeException("Stub!"); }
}
