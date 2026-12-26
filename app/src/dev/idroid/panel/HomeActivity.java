// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * The Home app Android starts, and nothing else: it brings the panel forward and leaves.
 *
 * The panel is one instance (MainActivity is singleTask), but Android keeps a Home activity in a
 * task of its own, separate from the task the app's icon opens, and an activity that is both can
 * end up existing twice: two panels, two camera links, two claims on the guest's visible slot.
 * This activity is the one in the home task instead. It never draws, it starts the panel in the
 * panel's own task and finishes, so the home task holds nothing that can become a second panel.
 *
 * It is declared disabled, and LauncherMode enables it with the setting; Android only starts it
 * while iDroid is the chosen Home app. Where the setting or the system it needs has gone since,
 * the alias is withdrawn and the phone is shown Android's picker rather than a Home screen that
 * cannot run anything.
 */
public final class HomeActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (LauncherMode.enabled(this)) {
            // CLEAR_TOP with NEW_TASK: the panel's task if it exists, brought to the front, and
            // the panel itself either way. Never a second one: MainActivity is singleTask.
            startActivity(new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
        } else {
            LauncherMode.recheck(this);
        }
        finish();
    }
}
