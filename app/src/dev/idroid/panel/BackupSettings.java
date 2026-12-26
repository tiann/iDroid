// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.nio.charset.StandardCharsets;

import dev.idroid.panel.BackupAccess.Action;

final class BackupSettings {
    private static final int CREATE = 810, CHECK = 811, RESTORE = 812;
    private final Activity a;
    private final Runnable render;
    private TextView progress;
    private Button cancel;

    BackupSettings(Activity a, Runnable render) {
        this.a = a;
        this.render = render;
    }

    void leave() {
        if (progress != null) {
            progress.removeCallbacks(tick);
            progress = null;
            cancel = null;
            a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private final Runnable tick = new Runnable() {
        public void run() {
            if (progress == null) return;
            BackupJob job = BackupJob.current;
            if (job == null || job.result != null) {
                render.run();
                return;
            }
            progress.setText(job.finishing ? a.getString(R.string.backup_finishing)
                    : a.getString(R.string.backup_progress, Setup.bytes(job.bytes)));
            if (job.finishing && cancel != null) cancel.setEnabled(false);
            progress.postDelayed(this, 500);
        }
    };

    void show(Ui ui, LinearLayout body) {
        BackupJob job = BackupJob.current;
        if (job != null && job.result == null) {
            a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            ui.text(body, a.getString(job.cleanupOnly ? R.string.backup_cleanup : title(job.action)),
                    19, ui.textPrimary, 12);
            ui.progress(body, 16).setIndeterminate(true);
            progress = ui.text(body, "", 15, ui.textSecondary, 16);
            progress.post(tick);
            if (job.action != Action.DISCARD && job.action != Action.SWAP && !job.finishing)
                cancel = ui.button(body, a.getString(android.R.string.cancel), v -> {
                    job.cancel();
                    v.setEnabled(false);
                });
            return;
        }
        if (job != null)
            ui.text(body, a.getString(message(job), Setup.bytes(job.bytes)), 16,
                    job.result == BackupJob.Result.DONE || job.result == BackupJob.Result.CLEANED
                            ? ui.ok : ui.warn, 12);
        ui.paragraph(body, a.getText(R.string.backup_intro));
        LinearLayout group = ui.card(body, null);
        row(ui, group, Action.EXPORT, R.string.backup_export_detail, () -> pick(CREATE));
        row(ui, group, Action.VERIFY, R.string.backup_verify_detail, () -> pick(CHECK));
        BackupStorage storage = BackupJob.storage(a);
        if (storage.unfinished())
            ui.row(group, a.getString(R.string.backup_cleanup), a.getString(R.string.backup_cleanup_detail), v -> {
                if (!BackupJob.retryCleanup(a)) notice(R.string.backup_busy);
                else render.run();
            });
        if (storage.saved.exists()) {
            group = ui.card(body, a.getString(R.string.backup_local));
            row(ui, group, Action.SWAP, R.string.backup_swap_detail,
                    () -> confirm(Action.SWAP, R.string.backup_swap_warning));
            row(ui, group, Action.DISCARD, R.string.backup_discard_detail,
                    () -> confirm(Action.DISCARD, R.string.backup_discard_warning));
        } else {
            row(ui, group, Action.RESTORE, R.string.backup_restore_detail, () -> pick(RESTORE));
        }
        ui.paragraph(body, a.getString(R.string.backup_free, Setup.bytes(a.getFilesDir().getUsableSpace())));
    }

    private void row(Ui ui, LinearLayout group, Action action, int detail, Runnable execute) {
        ui.row(group, a.getString(title(action)), a.getString(detail), v -> execute.run());
    }

    private static int title(Action action) {
        switch (action) {
            case EXPORT: return R.string.backup_export;
            case VERIFY: return R.string.backup_verify;
            case RESTORE: return R.string.backup_restore;
            case SWAP: return R.string.backup_swap;
            default: return R.string.backup_discard;
        }
    }

    private static int message(BackupJob job) {
        switch (job.result) {
            case LIMIT: return R.string.backup_limit;
            case CREATE_FAILED: return R.string.backup_create_failed;
            case HARD_LINK: return R.string.backup_hard_link;
            case OUTPUT_FAILED: return R.string.backup_output_failed;
            case EXPORT_FAILED: return R.string.backup_export_failed;
            case NO_SPACE: return R.string.backup_space;
            case DIFFERENT_INSTALLATION: return R.string.backup_different_installation;
            case PENDING_SHARE: return R.string.backup_pending_share;
            case CANCELLED: return R.string.backup_cancelled;
            case CLEANED: return R.string.backup_cleaned;
            case CLEANUP_FAILED: return R.string.backup_cleanup_failed;
            case UNCHANGED: return R.string.backup_unchanged;
            case SWITCH_UNKNOWN: return R.string.backup_switch_unknown;
            case DONE:
                switch (job.action) {
                    case EXPORT: return R.string.backup_exported;
                    case VERIFY: return R.string.backup_verified;
                    case DISCARD: return R.string.backup_deleted;
                    default: return R.string.backup_restored;
                }
            default: return R.string.backup_failed;
        }
    }

    private void confirm(Action action, int warning) {
        Dialogs.danger(Dialogs.builder(a).setTitle(title(action)).setMessage(warning)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(title(action), (d, w) -> start(action, null, new byte[0])).show());
    }

    private void pick(int request) {
        boolean create = request == CREATE;
        Intent picker = create ? new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                : new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try { a.startActivityForResult(picker, request); }
        catch (android.content.ActivityNotFoundException e) {
            notice(create ? R.string.backup_create_failed : R.string.backup_picker_error);
        }
    }

    private void notice(int message) {
        Dialogs.builder(a).setMessage(message).setPositiveButton(android.R.string.ok, null).show();
    }

    private EditText password(LinearLayout fields, int hint) {
        EditText field = new EditText(a);
        field.setHint(hint);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        field.setSaveEnabled(false);
        field.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        fields.addView(field);
        return field;
    }

    void picked(int request, int result, Intent data) {
        if (request != CREATE && request != CHECK && request != RESTORE) return;
        if (result != Activity.RESULT_OK || data == null || !Device.PHONE.installed(a)
                || Device.current(a) != Device.PHONE) return;
        Uri uri = data.getData();
        if (uri == null || !"content".equals(uri.getScheme()) || IosFiles.AUTHORITY.equals(uri.getAuthority())
                || (request == CREATE && !DocumentsContract.isTreeUri(uri))) {
            notice(request == CREATE ? R.string.backup_create_failed : R.string.backup_picker_error);
            return;
        }
        Action action = request == CREATE ? Action.EXPORT : request == CHECK ? Action.VERIFY : Action.RESTORE;
        LinearLayout fields = new LinearLayout(a);
        fields.setOrientation(LinearLayout.VERTICAL);
        EditText first = password(fields, R.string.backup_password);
        EditText second = request == CREATE ? password(fields, R.string.backup_confirm) : null;
        int detail = request == CREATE ? R.string.backup_export_warning
                : request == CHECK ? R.string.backup_verify_prompt : R.string.backup_restore_warning;
        Dialogs.Modal dialog = Dialogs.builder(a).setTitle(title(action)).setMessage(detail).setView(fields)
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(title(action), null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        if (!action.leavesGuestRunning()) Dialogs.danger(dialog);
        Button button = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        button.setOnClickListener(v -> {
            String pass = first.getText().toString();
            if (pass.isEmpty() || pass.contains("\n") || pass.contains("\r")) {
                first.setError(a.getString(R.string.backup_required));
                return;
            }
            if (second != null && (pass.codePointCount(0, pass.length()) < 12
                    || !pass.contentEquals(second.getText()))) {
                second.setError(a.getString(R.string.backup_invalid));
                return;
            }
            byte[] password = pass.getBytes(StandardCharsets.UTF_8);
            if (password.length > 4095) {
                java.util.Arrays.fill(password, (byte) 0);
                first.setError(a.getString(R.string.backup_required));
                return;
            }
            dialog.dismiss();
            start(action, uri, password);
        });
    }

    private void start(Action action, Uri uri, byte[] password) {
        if (!BackupJob.start(a, action, uri, password)) notice(R.string.backup_busy);
        else render.run();
    }
}
