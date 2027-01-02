// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.provider.Settings;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/**
 * Android SharedPreferences wrapper for "Desktop on a computer" configuration and
 * synchronization with MacControls' Alt/Cmd swap preference.
 */
final class MacDesktopPrefs {
    private static final String PREFS = "mac-desktop";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_HOST_OS = "host_os";
    private static final String KEY_MODE = "mode";
    private static final String KEY_PRESET = "preset";
    private static final String KEY_CUSTOM_W = "custom_w";
    private static final String KEY_CUSTOM_H = "custom_h";
    private static final String KEY_FORWARD_AUDIO = "forward_audio";
    private static final String KEY_TURN_SCREEN_OFF = "turn_screen_off";
    private static final String KEY_NATURAL_SCROLL = "natural_scroll";
    private static final String KEY_HIDE_OVERLAY = "hide_overlay";
    private static final String KEY_VIDEO_CODEC = "video_codec";
    private static final String KEY_VIDEO_BIT_RATE = "video_bit_rate";
    private static final String KEY_FULL_RANGE_COLOR = "full_range_color";
    private static final String KEY_ROTATION_STRATEGY = "rotation_strategy";
    private static final String KEY_ROTATION_COMPATIBILITY_ENABLED = "rotation_compatibility_enabled";
    private static final String KEY_TARGET_DISPLAY_ID = "target_display_id";
    private static final String KEY_TARGET_DISPLAY_CONNECTION_TOKEN = "target_display_connection_token";
    private static final String KEY_LEGACY_TARGET_DISPLAY_UNIQUE_ID = "target_display_unique_id";

    private static volatile Set<MacDesktop.VideoCodec> cachedCodecs;

    private MacDesktopPrefs() { }

    /**
     * Queries MediaCodecList once per process for hardware encoders supporting surface input
     * (used by scrcpy virtual display / screen capture). Always retains H.264 as fallback.
     */
    static Set<MacDesktop.VideoCodec> availableVideoCodecs() {
        Set<MacDesktop.VideoCodec> cached = cachedCodecs;
        if (cached != null) return cached;
        EnumSet<MacDesktop.VideoCodec> found = EnumSet.of(MacDesktop.VideoCodec.H264);
        try {
            MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
            for (MediaCodecInfo info : infos) {
                if (!info.isEncoder() || !isHardwareEncoder(info)) continue;
                for (String type : info.getSupportedTypes()) {
                    MacDesktop.VideoCodec codec = MacDesktop.VideoCodec.fromMimeType(type);
                    if (codec == null || found.contains(codec)) continue;
                    try {
                        MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(type);
                        if (caps != null && supportsSurfaceInput(caps)) {
                            found.add(codec);
                        }
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
        } catch (RuntimeException ignored) {
        }
        Set<MacDesktop.VideoCodec> result = Collections.unmodifiableSet(found);
        cachedCodecs = result;
        return result;
    }

    private static boolean isHardwareEncoder(MediaCodecInfo info) {
        if (Build.VERSION.SDK_INT >= 29) {
            return !info.isAlias() && info.isHardwareAccelerated() && !info.isSoftwareOnly();
        }
        String name = info.getName().toLowerCase(Locale.ROOT);
        return !name.startsWith("omx.google.") && !name.startsWith("c2.android.");
    }

    private static boolean supportsSurfaceInput(MediaCodecInfo.CodecCapabilities caps) {
        if (caps.colorFormats == null) return false;
        for (int fmt : caps.colorFormats) {
            if (fmt == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) return true;
        }
        return false;
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean rotationCompatibilityEnabled(Context c) {
        return prefs(c).getBoolean(KEY_ROTATION_COMPATIBILITY_ENABLED, false);
    }

    static void setRotationCompatibilityEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_ROTATION_COMPATIBILITY_ENABLED, enabled).apply();
    }

    enum RotationStrategy {
        MACOS(R.string.settings_mac_rotation_macos),
        VISION_PRO(R.string.settings_mac_rotation_vision_pro),
        APPLE_TV(R.string.settings_mac_rotation_apple_tv);

        final int label;

        RotationStrategy(int label) {
            this.label = label;
        }

        static RotationStrategy saved(Context c) {
            return fromName(prefs(c).getString(KEY_ROTATION_STRATEGY, MACOS.name()));
        }

        static RotationStrategy current(Context c) {
            return fromName(MacDesktop.effectiveRotationStrategyName(
                    rotationCompatibilityEnabled(c), prefs(c).getString(KEY_ROTATION_STRATEGY, MACOS.name())));
        }

        static RotationStrategy active(Context c) {
            BootedSettings.RotationSnapshot snapshot = BootedSettings.activeRotationSnapshot(c);
            return fromName(MacDesktop.activeRotationStrategyName(
                    snapshot == null ? null : snapshot.strategyName,
                    rotationCompatibilityEnabled(c),
                    prefs(c).getString(KEY_ROTATION_STRATEGY, MACOS.name())));
        }

        private static RotationStrategy fromName(String name) {
            try { return valueOf(MacDesktop.effectiveRotationStrategyName(true, name)); }
            catch (IllegalArgumentException ignored) { return MACOS; }
        }

        void save(Context c) {
            prefs(c).edit().putString(KEY_ROTATION_STRATEGY, name()).apply();
        }
    }

    static int targetDisplayId(Context c) {
        return prefs(c).getInt(KEY_TARGET_DISPLAY_ID, -1);
    }

    static String targetDisplayConnectionToken(Context c) {
        return prefs(c).getString(KEY_TARGET_DISPLAY_CONNECTION_TOKEN, null);
    }

    static boolean hasSavedTarget(Context c) {
        return MacDesktop.hasSavedDisplayTarget(targetDisplayId(c), targetDisplayConnectionToken(c));
    }

    static String activeTargetDisplayConnectionToken(Context c) {
        BootedSettings.RotationSnapshot snapshot = BootedSettings.activeRotationSnapshot(c);
        return MacDesktop.activeRotationTargetIdentity(
                snapshot != null, snapshot == null ? null : snapshot.targetConnectionToken,
                targetDisplayConnectionToken(c));
    }

    static boolean activeTargetConfigured(Context c) {
        BootedSettings.RotationSnapshot snapshot = BootedSettings.activeRotationSnapshot(c);
        return MacDesktop.activeRotationTargetConfigured(snapshot != null,
                snapshot == null ? -1 : snapshot.targetDisplayId,
                snapshot == null ? null : snapshot.targetConnectionToken,
                targetDisplayId(c), targetDisplayConnectionToken(c));
    }

    static void setTargetDisplay(Context c, int displayId, String connectionToken) {
        SharedPreferences.Editor edit = prefs(c).edit();
        if (displayId < 0 || !MacDesktop.hasDisplayIdentity(connectionToken)) {
            edit.remove(KEY_TARGET_DISPLAY_ID).remove(KEY_TARGET_DISPLAY_CONNECTION_TOKEN)
                    .remove(KEY_LEGACY_TARGET_DISPLAY_UNIQUE_ID);
        } else {
            edit.putInt(KEY_TARGET_DISPLAY_ID, displayId).putString(KEY_TARGET_DISPLAY_CONNECTION_TOKEN, connectionToken)
                    .remove(KEY_LEGACY_TARGET_DISPLAY_UNIQUE_ID);
        }
        edit.apply();
    }

    static MacDesktop.Config load(Context c) {
        SharedPreferences p = prefs(c);
        MacDesktop.Config cfg = new MacDesktop.Config();
        cfg.enabled = p.getBoolean(KEY_ENABLED, false);
        cfg.hostOs = MacDesktop.HostOs.fromName(p.getString(KEY_HOST_OS, null));
        cfg.mode = MacDesktop.Mode.fromName(p.getString(KEY_MODE, null), Build.VERSION.SDK_INT);
        cfg.preset = MacDesktop.Preset.fromName(p.getString(KEY_PRESET, null));
        int rawW = p.getInt(KEY_CUSTOM_W, MacDesktop.DEFAULT_WIDTH);
        int rawH = p.getInt(KEY_CUSTOM_H, MacDesktop.DEFAULT_HEIGHT);
        cfg.customWidth = MacDesktop.clampWidth(Math.max(rawW, rawH));
        cfg.customHeight = MacDesktop.clampHeight(Math.min(rawW, rawH));
        cfg.forwardAudio = p.getBoolean(KEY_FORWARD_AUDIO, true);
        cfg.turnScreenOff = p.getBoolean(KEY_TURN_SCREEN_OFF, true);
        cfg.naturalScroll = p.getBoolean(KEY_NATURAL_SCROLL, false);
        cfg.hideOverlay = p.getBoolean(KEY_HIDE_OVERLAY, true);
        cfg.videoCodec = MacDesktop.VideoCodec.parseSaved(p.getString(KEY_VIDEO_CODEC, null));
        cfg.videoBitRate = MacDesktop.VideoBitRate.fromName(p.getString(KEY_VIDEO_BIT_RATE, null));
        cfg.fullRangeColor = p.getBoolean(KEY_FULL_RANGE_COLOR, true);
        return cfg;
    }

    static void save(Context c, MacDesktop.Config cfg) {
        if (cfg == null) return;
        int w = MacDesktop.clampWidth(Math.max(cfg.customWidth, cfg.customHeight));
        int h = MacDesktop.clampHeight(Math.min(cfg.customWidth, cfg.customHeight));
        SharedPreferences.Editor ed = prefs(c).edit()
                .putBoolean(KEY_ENABLED, cfg.enabled)
                .putString(KEY_HOST_OS, (cfg.hostOs != null ? cfg.hostOs : MacDesktop.HostOs.MACOS).name())
                .putString(KEY_MODE, (cfg.mode != null ? cfg.mode : MacDesktop.Mode.defaultModeForApi(Build.VERSION.SDK_INT)).name())
                .putString(KEY_PRESET, (cfg.preset != null ? cfg.preset : MacDesktop.Preset.AUTO).name())
                .putInt(KEY_CUSTOM_W, w)
                .putInt(KEY_CUSTOM_H, h)
                .putBoolean(KEY_FORWARD_AUDIO, cfg.forwardAudio)
                .putBoolean(KEY_TURN_SCREEN_OFF, cfg.turnScreenOff)
                .putBoolean(KEY_NATURAL_SCROLL, cfg.naturalScroll)
                .putBoolean(KEY_HIDE_OVERLAY, cfg.hideOverlay)
                .putString(KEY_VIDEO_BIT_RATE, (cfg.videoBitRate != null ? cfg.videoBitRate : MacDesktop.VideoBitRate.defaultBitRate()).name())
                .putBoolean(KEY_FULL_RANGE_COLOR, cfg.fullRangeColor);
        if (cfg.videoCodec != null) ed.putString(KEY_VIDEO_CODEC, cfg.videoCodec.name());
        else ed.remove(KEY_VIDEO_CODEC);
        ed.apply();
    }

    static boolean swapAltCmd(Context c) {
        return c.getSharedPreferences(MacControls.PREFS, Context.MODE_PRIVATE)
                .getBoolean(MacControls.PREF_SWAP_ALT_CMD, false);
    }

    static void setSwapAltCmd(Context c, boolean swap) {
        c.getSharedPreferences(MacControls.PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(MacControls.PREF_SWAP_ALT_CMD, swap).apply();
    }

    static boolean isUsbDebuggingEnabled(Context c) {
        try {
            return Settings.Global.getInt(c.getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 1;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
