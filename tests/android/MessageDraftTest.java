// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Intent;
import android.os.Looper;

/** Run with app_process on Android. Constructs the draft without launching any SMS app. */
public final class MessageDraftTest {
    public static void main(String[] args) {
        Looper.prepareMainLooper(); // GuestClipboard's UI handler
        String body = "Hello 测试 🌍\nsmsto:+123?body=hello&address=456";
        if (GuestClipboard.messageDraft(null, body) != null
                || GuestClipboard.messageDraft("", body) != null) throw new AssertionError("unscoped draft");

        Intent draft = GuestClipboard.messageDraft("example.sms", body);
        if (!Intent.ACTION_SENDTO.equals(draft.getAction())
                || !"example.sms".equals(draft.getPackage())
                || !"smsto:".equals(draft.getDataString())
                || draft.getExtras().size() != 1
                || !body.equals(draft.getStringExtra("sms_body"))) throw new AssertionError("draft");
        System.out.println("MessageDraftTest: ok");
    }
}
