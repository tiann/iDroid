// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Intent
import android.os.Build
import android.text.InputType
import dev.idroid.panel.ui.ChoiceItem
import dev.idroid.panel.ui.Item
import dev.idroid.panel.ui.Option
import dev.idroid.panel.ui.RowItem
import dev.idroid.panel.ui.Section
import dev.idroid.panel.ui.SwitchItem

/** Getting around in the system: its buttons, Android's edges beside it, and what fingers and keys do. */
internal class ControlsPage(a: SettingsActivity) : SettingsPage(a) {
    override val title = R.string.settings_cat_controls
    override val available get() = device.iphone() || device == Device.PAD || device == Device.MAC

    override fun shown() { a.changed() }  // volume shortcuts can change the switch while Settings is away

    override fun sections(): List<Section> = when (device) {
        Device.PHONE, Device.PHONE_18 -> phone()
        Device.PAD -> listOf(alone(
            switch(R.string.settings_pad_zoom, PanelView.PAD_ZOOM, unset = true, keywords = "pinch 缩放 手势"),
            if (panel.getBoolean(PanelView.PAD_ZOOM, true)) R.string.settings_pad_zoom_on else R.string.settings_pad_zoom_off,
        ))
        Device.MAC -> mac()
        else -> emptyList()
    }

    private fun alone(item: Item, footer: Int) = Section(listOf(item), footer = text(footer))

    private fun phone() = buildList {
        add(Section(
            listOf(
                action(R.string.nav_title, "home control center assistivetouch 主屏幕 控制中心 快捷") {
                    a.startActivity(
                        Intent(a, MainActivity::class.java).setAction(GuestQuickActions.ACTION).addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP,
                        ),
                    )
                },
                switch(R.string.nav_button, QuickButton.ENABLED, unset = true, keywords = "assistivetouch 悬浮球"),
            ),
            footer = text(R.string.nav_button_detail),
        ))
        if (Build.VERSION.SDK_INT >= 29 && (HostPrivilege.hasSuBinary() || GestureBlocker.enabled(a)))
            addAll(androidGestures())
        // The bar and the strips that keep Android's gestures off the picture's edges.
        val capture = GestureBlocker.enabled(a)
        val bar = !capture && panel.getBoolean(MainActivity.NAV_BAR, false)
        if (Build.VERSION.SDK_INT >= 30) {
            add(Section(
                listOf(navigationSwitch(R.string.settings_nav_bar, MainActivity.NAV_BAR, keywords = "gesture home 手势 全面屏")),
                footer = if (capture) null else text(R.string.settings_nav_bar_on),
            ))
            add(Section(
                listOfNotNull(
                    navigationSwitch(R.string.settings_status_room, MainActivity.STATUS_ROOM, keywords = "notification shade 通知栏 下拉"),
                    if (bar) null else navigationSwitch(R.string.settings_bottom_room, MainActivity.BOTTOM_ROOM, keywords = "上滑"),
                ),
                footer = if (capture) null else text(R.string.settings_rooms_detail),
            ))
        }
        add(Section(
            listOf(
                navigationSwitch(R.string.settings_right_edge_home, MainActivity.RIGHT_EDGE_HOME, unset = true, keywords = "返回 侧滑"),
                navigationSwitch(R.string.settings_pin_screen, MainActivity.PIN_SCREEN, keywords = "app pinning 固定应用"),
            ),
            footer = if (capture) text(R.string.android_gestures_conflict) else null,
        ))
        val pip = MainActivity.hasPip(a)
        if (pip) add(Section(
            listOf(switch(R.string.settings_pip, MainActivity.PIP, keywords = "float window 小窗 悬浮窗 pip")),
            footer = text(R.string.settings_pip_on, device.words(device.kind)),
        ))
        add(alone(
            switch(R.string.stop_on_remove, BackgroundService.STOP_ON_REMOVE, keywords = "recents 最近任务 划掉"),
            R.string.stop_on_remove_detail,
        ))
        add(Section(
            listOf(switch(
                R.string.nav_home_cores, Kernel.HOME_CORES,
                keywords = "touch response latency SpringBoard CPU home-cores 滑动 跟手 延迟 大核",
            )),
            header = text(R.string.settings_advanced),
            footer = text(R.string.nav_home_cores_detail),
        ))
        if (device == Device.PHONE && Device.WATCH.installed(a)) {
            if (pip) add(alone(
                switch(R.string.companion_auto_float, WatchActivity.AUTO_FLOAT), R.string.companion_auto_float_detail,
            ))
            add(alone(
                switch(R.string.companion_alarms, NativeAlarms.ENABLED, keywords = "clock watch 手表 闹钟"),
                R.string.companion_alarms_detail,
            ))
        }
    }

    /** Root capture temporarily overrides these preferences; keep their saved values intact. */
    private fun navigationSwitch(title: Int, key: String, unset: Boolean = false, keywords: String = ""): Item {
        val capture = GestureBlocker.enabled(a)
        return SwitchItem(text(title), !capture && panel.getBoolean(key, unset), keywords, enabled = !capture) {
            if (!GestureBlocker.enabled(a)) {
                panel.edit().putBoolean(key, it).apply()
                a.changed()
            }
        }
    }

    private fun androidGestures(): List<Section> {
        val enabled = GestureBlocker.enabled(a)
        val mode = GestureBlocker.shortcut(a)
        val modes = listOf(GestureToggleKeys.UP, GestureToggleKeys.DOWN)
        val labels = listOf(text(R.string.android_gestures_up), text(R.string.android_gestures_down))
        val selected = modes.indexOf(mode)
        return listOf(
            Section(
                listOf(SwitchItem(
                    text(R.string.android_gestures_title), enabled,
                    "root immersive gesture navigation status bar notification shade quick settings 全面屏 手势 通知栏 控制中心",
                ) { GestureBlocker.setEnabled(a, it); a.changed() }),
                footer = text(R.string.android_gestures_detail),
            ),
            Section(
                listOf(
                    ChoiceItem(
                        text(R.string.android_gestures_shortcut), labels[selected],
                        { labels.map { Option(it) } }, selected,
                        note = text(R.string.android_gestures_screenshot), enabled = enabled,
                        keywords = "exit volume 快捷键 退出 音量 恢复",
                    ) {
                        if (GestureBlocker.enabled(a)) {
                            GestureBlocker.setShortcut(a, modes[it])
                            a.changed()
                        }
                    },
                    RowItem(
                        text(R.string.android_gestures_count), value = text(R.string.android_gestures_count_value, GestureBlocker.count(a)),
                        enabled = enabled,
                        keywords = "n taps 次数 连按 短按", onClick = ::askGestureCount,
                    ),
                ),
                footer = text(R.string.android_gestures_shortcut_detail),
            ),
        )
    }

    private fun askGestureCount() {
        if (!GestureBlocker.enabled(a)) return
        val minimum = GestureToggleKeys.minimum(GestureBlocker.shortcut(a))
        val maximum = GestureToggleKeys.MAX_COUNT
        val field = Dialogs.field(a).apply {
            setHint(R.string.android_gestures_count)
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(GestureBlocker.count(a).toString())
            selectAll()
        }
        val dialog = Dialogs.builder(a).setTitle(R.string.android_gestures_count)
            .setMessage(text(R.string.android_gestures_count_hint, minimum, maximum)).setView(field)
            .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok, null).show()
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)?.setOnClickListener {
            if (!GestureBlocker.enabled(a)) {
                dialog.dismiss()
                return@setOnClickListener
            }
            val count = field.text.toString().trim().toIntOrNull()
            if (count == null || count !in minimum..maximum) {
                field.error = text(R.string.android_gestures_count_hint, minimum, maximum)
                return@setOnClickListener
            }
            panel.edit().putInt(GestureBlocker.COUNT, count).apply()
            a.changed()
            dialog.dismiss()
        }
    }

    private fun mac(): List<Section> {
        val touch = MacTouchMode.get(panel)
        val capture = KeyboardCapture.enabled(a)
        return listOf(
            Section(
                listOf(ChoiceItem(
                    text(R.string.settings_mac_touch), text(touch.label),
                    { MacTouchMode.entries.map { Option(text(it.label)) } }, touch.ordinal,
                    note = text(R.string.settings_mac_mouse_detail), keywords = "mouse pointer 鼠标 触控板",
                ) { MacTouchMode.entries[it].select(panel); a.changed() }),
                footer = text(R.string.settings_mac_touch_external),
            ),
            Section(
                listOf(
                    switch(R.string.settings_mac_keyboard_button, MacControls.PREF_KEYBOARD_BUTTON, unset = true),
                    switch(R.string.settings_mac_top_handle, MacControls.PREF_TOP_HANDLE, unset = true),
                ),
                footer = text(R.string.settings_mac_keyboard_ways),
            ),
            // On a Mac the bridge is the keyboard's: its home is here, beside what it enables.
            Section(
                listOf(
                    SwitchItem(text(R.string.settings_mac_capture_keys), capture, "shortcut command 快捷键 组合键") {
                        KeyboardCapture.setEnabled(a, it)
                        a.changed()
                    },
                    privilege(when (KeyboardCapture.status(a)) {
                        KeyboardCapture.Status.ROOT -> HostPrivilege.Tier.DIRECT_ROOT
                        KeyboardCapture.Status.SHIZUKU ->
                            if (HostPrivilege.shizukuUid() == 0) HostPrivilege.Tier.SHIZUKU_ROOT
                            else HostPrivilege.Tier.SHIZUKU_ADB
                        else -> HostPrivilege.Tier.NONE
                    }),
                ),
                footer = text(
                    if (capture && !KeyboardCapture.ready(a)) R.string.settings_mac_capture_keys_needs_bridge
                    else R.string.settings_mac_capture_keys_on,
                ),
            ),
        )
    }
}
