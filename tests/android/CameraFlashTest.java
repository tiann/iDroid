// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * Host JVM unit tests for CameraFlash wire commands, AE/flash mode selection,
 * and AE precapture rules.
 */
public final class CameraFlashTest {
    private static int failures;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            System.err.println("FAIL: " + msg);
            failures++;
        }
    }

    private static void testCommands() {
        check(!CameraFlash.isStillCommand(0), "0 is not a still command");
        check(CameraFlash.isStillCommand(CameraFlash.CMD_STILL_FLASH_OFF), "1 is flash off");
        check(!CameraFlash.isStillCommand(2), "2 is CameraMetering.CLEAR_POINT, not still");
        check(CameraFlash.isStillCommand(CameraFlash.CMD_STILL_FLASH_ON), "3 is flash on");
        check(CameraFlash.isStillCommand(CameraFlash.CMD_STILL_FLASH_AUTO), "4 is flash auto");
        check(!CameraFlash.isStillCommand(5), "5 is not a still command");
    }

    private static void testAeAndFlashModes() {
        // Rear camera with full AE modes, torch off.
        check(CameraFlash.resolveAeMode(CameraFlash.CMD_STILL_FLASH_OFF, false, true, true, true, true)
                == CameraFlash.AE_MODE_ON, "flash off -> AE_MODE_ON");
        check(CameraFlash.resolveAeMode(CameraFlash.CMD_STILL_FLASH_ON, false, true, true, true, true)
                == CameraFlash.AE_MODE_ON_ALWAYS_FLASH, "flash on -> AE_MODE_ON_ALWAYS_FLASH");
        check(CameraFlash.resolveAeMode(CameraFlash.CMD_STILL_FLASH_AUTO, false, true, true, true, true)
                == CameraFlash.AE_MODE_ON_AUTO_FLASH, "flash auto -> AE_MODE_ON_AUTO_FLASH");

        // When AE controls flash, FLASH_MODE stays OFF.
        check(CameraFlash.resolveFlashMode(CameraFlash.CMD_STILL_FLASH_ON, true, false, true, true)
                == CameraFlash.FLASH_MODE_OFF, "AE always-flash leaves FLASH_MODE_OFF");
        // Fallback when HAL lacks CONTROL_AE_MODE_ON_ALWAYS_FLASH: single flash on still only.
        check(CameraFlash.resolveFlashMode(CameraFlash.CMD_STILL_FLASH_ON, true, false, true, false)
                == CameraFlash.FLASH_MODE_SINGLE, "fallback still flash -> FLASH_MODE_SINGLE");
        check(CameraFlash.resolveFlashMode(CameraFlash.CMD_STILL_FLASH_ON, false, false, true, false)
                == CameraFlash.FLASH_MODE_OFF, "fallback preview stays FLASH_MODE_OFF");

        // Active torch keeps AE_MODE_ON + FLASH_MODE_TORCH even during still capture.
        check(CameraFlash.resolveAeMode(CameraFlash.CMD_STILL_FLASH_ON, true, true, true, true, true)
                == CameraFlash.AE_MODE_ON, "torch active overrides AE flash mode");
        check(CameraFlash.resolveFlashMode(CameraFlash.CMD_STILL_FLASH_OFF, false, true, true, true)
                == CameraFlash.FLASH_MODE_TORCH, "torch active -> FLASH_MODE_TORCH");

        // Front / flashless camera always stays AE_MODE_ON + FLASH_MODE_OFF.
        check(CameraFlash.resolveAeMode(CameraFlash.CMD_STILL_FLASH_ON, false, false, true, true, true)
                == CameraFlash.AE_MODE_ON, "flashless -> AE_MODE_ON");
        check(CameraFlash.resolveFlashMode(CameraFlash.CMD_STILL_FLASH_ON, true, true, false, false)
                == CameraFlash.FLASH_MODE_OFF, "flashless -> FLASH_MODE_OFF");
    }

    private static void testPrecaptureRules() {
        check(!CameraFlash.needsAePrecapture(CameraFlash.CMD_STILL_FLASH_OFF, false, true, true, true,
                CameraFlash.AE_STATE_FLASH_REQUIRED), "flash off never precaptures");
        check(CameraFlash.needsAePrecapture(CameraFlash.CMD_STILL_FLASH_ON, false, true, true, true,
                CameraFlash.AE_STATE_CONVERGED), "flash on always precaptures when AE always-flash exists");
        check(!CameraFlash.needsAePrecapture(CameraFlash.CMD_STILL_FLASH_ON, false, true, true, false,
                CameraFlash.AE_STATE_FLASH_REQUIRED), "flash on skips precapture without AE always-flash");
        check(!CameraFlash.needsAePrecapture(CameraFlash.CMD_STILL_FLASH_ON, true, true, true, true,
                CameraFlash.AE_STATE_FLASH_REQUIRED), "active torch skips precapture");
        check(!CameraFlash.needsAePrecapture(CameraFlash.CMD_STILL_FLASH_AUTO, false, true, true, true,
                CameraFlash.AE_STATE_CONVERGED), "auto flash skips precapture in bright converged scene");
        check(CameraFlash.needsAePrecapture(CameraFlash.CMD_STILL_FLASH_AUTO, false, true, true, true,
                CameraFlash.AE_STATE_FLASH_REQUIRED), "auto flash precaptures when flash required");
        check(CameraFlash.needsAePrecapture(CameraFlash.CMD_STILL_FLASH_AUTO, false, true, true, true,
                CameraFlash.AE_STATE_SEARCHING), "auto flash precaptures while AE is searching");

        check(!CameraFlash.isAePrecaptureDone(CameraFlash.AE_STATE_PRECAPTURE), "PRECAPTURE not done");
        check(!CameraFlash.isAePrecaptureDone(CameraFlash.AE_STATE_SEARCHING), "SEARCHING not done");
        check(CameraFlash.isAePrecaptureDone(CameraFlash.AE_STATE_CONVERGED), "CONVERGED is done");
        check(CameraFlash.isAePrecaptureDone(CameraFlash.AE_STATE_FLASH_REQUIRED), "FLASH_REQUIRED is done");
        check(CameraFlash.isAePrecaptureDone(CameraFlash.AE_STATE_LOCKED), "LOCKED is done");
        check(CameraFlash.isAePrecaptureDone(CameraFlash.AE_STATE_INACTIVE), "INACTIVE is done");
    }

    public static void main(String[] args) {
        testCommands();
        testAeAndFlashModes();
        testPrecaptureRules();
        if (failures != 0) {
            System.err.println(failures + " CameraFlashTest failure(s)");
            System.exit(1);
        }
        System.out.println("CameraFlashTest: ok");
    }
}
