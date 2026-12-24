// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * Wire protocol and Camera2 AE/flash state helpers for CameraLink still captures.
 *
 * Kept free of Android framework types so flash mode mapping and AE precapture rules
 * can be verified directly in host JVM unit tests.
 */
final class CameraFlash {
    /** Still shutter command bytes sent from guest/camera/provider.m over camera.sock. */
    static final int CMD_STILL_FLASH_OFF = 1;
    static final int CMD_STILL_FLASH_ON = 3;
    static final int CMD_STILL_FLASH_AUTO = 4;

    // Mirror android.hardware.camera2.CameraMetadata constants for host JVM testability.
    static final int AE_MODE_ON = 1;
    static final int AE_MODE_ON_AUTO_FLASH = 2;
    static final int AE_MODE_ON_ALWAYS_FLASH = 3;

    static final int FLASH_MODE_OFF = 0;
    static final int FLASH_MODE_SINGLE = 1;
    static final int FLASH_MODE_TORCH = 2;

    static final int AE_STATE_INACTIVE = 0;
    static final int AE_STATE_SEARCHING = 1;
    static final int AE_STATE_CONVERGED = 2;
    static final int AE_STATE_LOCKED = 3;
    static final int AE_STATE_FLASH_REQUIRED = 4;
    static final int AE_STATE_PRECAPTURE = 5;

    private CameraFlash() {}

    static boolean isStillCommand(int cmd) {
        return cmd == CMD_STILL_FLASH_OFF
                || cmd == CMD_STILL_FLASH_ON
                || cmd == CMD_STILL_FLASH_AUTO;
    }

    /**
     * Selects CONTROL_AE_MODE for a preview or still request. Returns -1 if none of the
     * applicable AE modes are supported by the camera.
     */
    static int resolveAeMode(int flashMode, boolean torchOn, boolean hasFlash,
                             boolean supportsAeOn, boolean supportsAeAutoFlash,
                             boolean supportsAeAlwaysFlash) {
        if (!torchOn && hasFlash) {
            if (flashMode == CMD_STILL_FLASH_ON && supportsAeAlwaysFlash)
                return AE_MODE_ON_ALWAYS_FLASH;
            if (flashMode == CMD_STILL_FLASH_AUTO && supportsAeAutoFlash)
                return AE_MODE_ON_AUTO_FLASH;
        }
        return supportsAeOn ? AE_MODE_ON : -1;
    }

    /**
     * Selects FLASH_MODE for a preview or still request. When CONTROL_AE_MODE_ON_ALWAYS_FLASH
     * or CONTROL_AE_MODE_ON_AUTO_FLASH is active, Camera2 drives the flash from AE so FLASH_MODE
     * stays OFF; if a device lacks ON_ALWAYS_FLASH, fall back to FLASH_MODE_SINGLE on stills.
     */
    static int resolveFlashMode(int flashMode, boolean isStillCapture, boolean torchOn,
                                boolean hasFlash, boolean supportsAeAlwaysFlash) {
        if (!hasFlash) return FLASH_MODE_OFF;
        if (torchOn) return FLASH_MODE_TORCH;
        if (isStillCapture && flashMode == CMD_STILL_FLASH_ON && !supportsAeAlwaysFlash)
            return FLASH_MODE_SINGLE;
        return FLASH_MODE_OFF;
    }

    /**
     * Whether a still capture needs a Camera2 AE precapture sequence before firing.
     * Forced flash always meters via precapture when ON_ALWAYS_FLASH is supported; auto flash
     * skips precapture when AE is already converged (bright scene) to avoid shutter lag.
     */
    static boolean needsAePrecapture(int flashMode, boolean torchOn, boolean hasFlash,
                                     boolean supportsAeAutoFlash, boolean supportsAeAlwaysFlash,
                                     int lastAeState) {
        if (torchOn || !hasFlash) return false;
        if (flashMode == CMD_STILL_FLASH_ON) return supportsAeAlwaysFlash;
        if (flashMode == CMD_STILL_FLASH_AUTO)
            return supportsAeAutoFlash && lastAeState != AE_STATE_CONVERGED;
        return false;
    }

    /** True once Camera2 AE precapture metering has settled and the still shot can fire. */
    static boolean isAePrecaptureDone(int aeState) {
        return aeState == AE_STATE_CONVERGED
                || aeState == AE_STATE_FLASH_REQUIRED
                || aeState == AE_STATE_LOCKED
                || aeState == AE_STATE_INACTIVE;
    }
}
