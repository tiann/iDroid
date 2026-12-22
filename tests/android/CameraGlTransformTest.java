// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

public final class CameraGlTransformTest {
    private static int failures;

    private static void checkEq(int expected, int actual, String label) {
        if (expected != actual) {
            System.err.println("FAIL: " + label + ": expected " + expected + ", got " + actual);
            failures++;
        }
    }

    private static void checkNear(float expected, float actual, String label) {
        if (Math.abs(expected - actual) > 1e-4f) {
            System.err.println("FAIL: " + label + ": expected " + expected + ", got " + actual);
            failures++;
        }
    }

    private static float[] makeStMatrix(int rotCw, boolean flipH, boolean flipV) {
        float[] m = new float[16];
        switch (rotCw) {
            case 90:
                m[1] = -1f;
                m[4] = -1f;
                break;
            case 180:
                m[0] = -1f;
                m[5] = 1f;
                break;
            case 270:
                m[1] = 1f;
                m[4] = 1f;
                break;
            default:
                m[0] = 1f;
                m[5] = -1f;
                break;
        }
        if (flipH) {
            m[0] = -m[0];
            m[1] = -m[1];
        }
        if (flipV) {
            m[4] = -m[4];
            m[5] = -m[5];
        }
        // Real SurfaceTexture transforms keep [0, 1]^2 mapped onto [0, 1]^2 around (0.5, 0.5).
        m[12] = 0.5f - 0.5f * (m[0] + m[4]);
        m[13] = 0.5f - 0.5f * (m[1] + m[5]);
        return m;
    }

    private static void applySampleTransform(
            float px, float py, float[] sampleMat, float[] stMatrix, float[] outSt) {
        float uvx = sampleMat[0] * px + sampleMat[2] * py + 0.5f;
        float uvy = sampleMat[1] * px + sampleMat[3] * py + 0.5f;
        float vx = uvx;
        float vy = 1.0f - uvy;
        outSt[0] = stMatrix[0] * vx + stMatrix[4] * vy + stMatrix[12];
        outSt[1] = stMatrix[1] * vx + stMatrix[5] * vy + stMatrix[13];
    }

    private static void expectedRawStForRotation(
            float px, float py, int desiredRotDeg, float[] outRaw) {
        float[] idSt = makeStMatrix(0, false, false);
        float[] targetMat;
        switch (CameraGlTransform.normalizeRotation(desiredRotDeg)) {
            case 90:
                targetMat = new float[]{0f, -1f, 1f, 0f};
                break;
            case 180:
                targetMat = new float[]{-1f, 0f, 0f, -1f};
                break;
            case 270:
                targetMat = new float[]{0f, 1f, -1f, 0f};
                break;
            default:
                targetMat = new float[]{1f, 0f, 0f, 1f};
                break;
        }
        applySampleTransform(px, py, targetMat, idSt, outRaw);
    }

    private static void testNormalizeRotation() {
        checkEq(0, CameraGlTransform.normalizeRotation(0), "rot 0");
        checkEq(90, CameraGlTransform.normalizeRotation(90), "rot 90");
        checkEq(180, CameraGlTransform.normalizeRotation(180), "rot 180");
        checkEq(270, CameraGlTransform.normalizeRotation(270), "rot 270");
        checkEq(0, CameraGlTransform.normalizeRotation(360), "rot 360");
        checkEq(270, CameraGlTransform.normalizeRotation(-90), "rot -90");
        checkEq(0, CameraGlTransform.normalizeRotation(45), "rot non-cardinal");
    }

    private static void testDetectStMatrixRotationAndMirror() {
        checkEq(0, CameraGlTransform.detectStMatrixRotationCw(null), "null stMatrix");
        checkEq(0, CameraGlTransform.detectStMatrixRotationCw(new float[4]), "short stMatrix");
        checkEq(0, CameraGlTransform.detectStMatrixRotationCw(makeStMatrix(0, false, false)), "stMatrix 0");
        checkEq(90, CameraGlTransform.detectStMatrixRotationCw(makeStMatrix(90, false, false)), "stMatrix 90");
        checkEq(180, CameraGlTransform.detectStMatrixRotationCw(makeStMatrix(180, false, false)), "stMatrix 180");
        checkEq(270, CameraGlTransform.detectStMatrixRotationCw(makeStMatrix(270, false, false)), "stMatrix 270");
        checkEq(90, CameraGlTransform.detectStMatrixRotationCw(makeStMatrix(90, true, false)), "stMatrix 90+flipH");

        checkEq(0, CameraGlTransform.detectStMatrixMirrored(null) ? 1 : 0, "null mirrored");
        checkEq(0, CameraGlTransform.detectStMatrixMirrored(makeStMatrix(90, false, false)) ? 1 : 0, "unmirrored 90");
        checkEq(1, CameraGlTransform.detectStMatrixMirrored(makeStMatrix(90, true, false)) ? 1 : 0, "mirrored 90 flipH");
        checkEq(1, CameraGlTransform.detectStMatrixMirrored(makeStMatrix(0, false, true)) ? 1 : 0, "mirrored 0 flipV");
        checkEq(0, CameraGlTransform.detectStMatrixMirrored(makeStMatrix(180, true, true)) ? 1 : 0, "double flip unmirrored");
    }

    private static void testAsymmetricDihedralCompensation() {
        int[] rots = {0, 90, 180, 270};
        boolean[][] flips = {{false, false}, {true, false}, {false, true}};
        float px = 0.3f;
        float py = -0.2f;
        float[] actualSt = new float[2];
        float[] expectedSt = new float[2];

        for (int stRot : rots) {
            for (boolean[] flip : flips) {
                float[] stMatrix = makeStMatrix(stRot, flip[0], flip[1]);
                for (int desiredRot : rots) {
                    float[] sampleMat = CameraGlTransform.computeOesSampleMatrix(desiredRot, stMatrix);
                    applySampleTransform(px, py, sampleMat, stMatrix, actualSt);
                    expectedRawStForRotation(px, py, desiredRot, expectedSt);
                    String label = "st=" + stRot + " flipH=" + flip[0] + " flipV=" + flip[1]
                            + " desired=" + desiredRot;
                    checkNear(expectedSt[0], actualSt[0], label + " st.x");
                    checkNear(expectedSt[1], actualSt[1], label + " st.y");
                }
            }
        }
    }

    private static void testAspectAndRotationCompensation() {
        // V2419A back camera: raw 1920x1440, sensorOrientation=90 (desiredRawRot=0), stMatrix bakes 90 CW.
        float[] st90 = makeStMatrix(90, false, false);
        checkEq(270, CameraGlTransform.computeShaderRotation(0, st90), "V2419A shaderRot");
        float[] aspectV2419A = CameraGlTransform.computeOesAspectScale(1920, 1440, 1280, 960, 0, st90);
        checkNear(1.0f, aspectV2419A[0], "V2419A aspect X");
        checkNear(1.0f, aspectV2419A[1], "V2419A aspect Y");

        // Unrotated 4:3 back camera: raw 1920x1440, desiredRawRot=0, stMatrix 0 CW.
        float[] st0 = makeStMatrix(0, false, false);
        checkEq(0, CameraGlTransform.computeShaderRotation(0, st0), "unrotated shaderRot");
        float[] aspect43 = CameraGlTransform.computeOesAspectScale(1920, 1440, 1280, 960, 0, st0);
        checkNear(1.0f, aspect43[0], "unrotated 4:3 aspect X");
        checkNear(1.0f, aspect43[1], "unrotated 4:3 aspect Y");

        // 16:9 stream (1920x1080) center-cropped into 4:3 (1280x960): crop X to 0.75.
        float[] aspect169 = CameraGlTransform.computeOesAspectScale(1920, 1080, 1280, 960, 0, st0);
        checkNear(0.75f, aspect169[0], "16:9->4:3 crop X");
        checkNear(1.0f, aspect169[1], "16:9->4:3 crop Y");

        // Front camera: sensorOrientation=270 (desiredRawRot=180) with stMatrix=0 and mirrored stMatrix=270.
        checkEq(180, CameraGlTransform.computeShaderRotation(180, st0), "front st0 shaderRot");
        checkEq(270, CameraGlTransform.computeShaderRotation(180, makeStMatrix(270, false, false)), "front st270 shaderRot");
        float[] aspectFront = CameraGlTransform.computeOesAspectScale(
                1920, 1440, 1280, 960, 180, makeStMatrix(270, true, false));
        checkNear(1.0f, aspectFront[0], "front st270 aspect X");
        checkNear(1.0f, aspectFront[1], "front st270 aspect Y");

        // Invalid dimensions fall back safely to 1:1.
        float[] invalid = CameraGlTransform.computeOesAspectScale(0, 1080, 1280, 960, 0, st0);
        checkNear(1.0f, invalid[0], "invalid aspect X");
        checkNear(1.0f, invalid[1], "invalid aspect Y");
    }

    private static void testBt601VideoRange420v() {
        checkEq(16, CameraGlTransform.rgbToVideoY(0f, 0f, 0f), "black Y");
        checkEq(128, CameraGlTransform.rgbToVideoU(0f, 0f, 0f), "black U");
        checkEq(128, CameraGlTransform.rgbToVideoV(0f, 0f, 0f), "black V");

        checkEq(235, CameraGlTransform.rgbToVideoY(1f, 1f, 1f), "white Y");
        checkEq(128, CameraGlTransform.rgbToVideoU(1f, 1f, 1f), "white U");
        checkEq(128, CameraGlTransform.rgbToVideoV(1f, 1f, 1f), "white V");

        checkEq(81, CameraGlTransform.rgbToVideoY(1f, 0f, 0f), "red Y");
        checkEq(90, CameraGlTransform.rgbToVideoU(1f, 0f, 0f), "red U");
        checkEq(240, CameraGlTransform.rgbToVideoV(1f, 0f, 0f), "red V");

        checkEq(145, CameraGlTransform.rgbToVideoY(0f, 1f, 0f), "green Y");
        checkEq(54, CameraGlTransform.rgbToVideoU(0f, 1f, 0f), "green U");
        checkEq(34, CameraGlTransform.rgbToVideoV(0f, 1f, 0f), "green V");

        checkEq(41, CameraGlTransform.rgbToVideoY(0f, 0f, 1f), "blue Y");
        checkEq(240, CameraGlTransform.rgbToVideoU(0f, 0f, 1f), "blue U");
        checkEq(110, CameraGlTransform.rgbToVideoV(0f, 0f, 1f), "blue V");
    }

    private static void testGlOutputSizeAnd16x9Framing() {
        int[] sz43 = CameraGlTransform.computeGlOutputSize(1920, 1440, 0);
        checkEq(1280, sz43[0], "4:3 outW");
        checkEq(960, sz43[1], "4:3 outH");

        // 16:9 source preserves 16:9 so the guest's 1280x720 video preset does not crop twice.
        int[] sz169 = CameraGlTransform.computeGlOutputSize(1920, 1080, 0);
        checkEq(1280, sz169[0], "16:9 outW");
        checkEq(720, sz169[1], "16:9 outH");
        float[] st0 = makeStMatrix(0, false, false);
        float[] noCrop = CameraGlTransform.computeOesAspectScale(1920, 1080, sz169[0], sz169[1], 0, st0);
        checkNear(1.0f, noCrop[0], "16:9->1280x720 no crop X");
        checkNear(1.0f, noCrop[1], "16:9->1280x720 no crop Y");

        // Verify guest fill_nv12 framing math for 1280x720 video output matches 100% of the GL frame.
        int dstW = 1280, dstH = 720;
        int cropW = sz169[0], cropH = sz169[1];
        if (sz169[0] * dstH > sz169[1] * dstW) cropW = (sz169[1] * dstW / dstH) & ~1;
        else if (sz169[0] * dstH < sz169[1] * dstW) cropH = (sz169[0] * dstH / dstW) & ~1;
        checkEq(1280, cropW, "guest 16:9 video cropW");
        checkEq(720, cropH, "guest 16:9 video cropH");

        // Rotated 16:9 (1080x1920 rotated 90 deg -> 16:9 landscape) also yields 1280x720.
        int[] szRot169 = CameraGlTransform.computeGlOutputSize(1080, 1920, 90);
        checkEq(1280, szRot169[0], "rot90 16:9 outW");
        checkEq(720, szRot169[1], "rot90 16:9 outH");

        // Portrait 9:16 fits within 960 height and stays aligned (W % 4 == 0, H % 2 == 0).
        int[] sz916 = CameraGlTransform.computeGlOutputSize(1080, 1920, 0);
        checkEq(540, sz916[0], "9:16 outW");
        checkEq(960, sz916[1], "9:16 outH");
        checkEq(0, sz916[0] & 3, "9:16 outW aligned to 4");
        checkEq(0, sz916[1] & 1, "9:16 outH aligned to 2");

        // Invalid dimensions fall back safely to UNIFIED_WIDTH x UNIFIED_HEIGHT.
        int[] szBad = CameraGlTransform.computeGlOutputSize(0, 1080, 0);
        checkEq(CameraGlTransform.UNIFIED_WIDTH, szBad[0], "invalid outW");
        checkEq(CameraGlTransform.UNIFIED_HEIGHT, szBad[1], "invalid outH");
    }

    private static void testPendingPreviewMetadataAcrossShutterCapture() {
        CameraGlTransform.PendingPreview slot = new CameraGlTransform.PendingPreview();
        float[] out = new float[16];

        // No pending preview: shutter capture replacing OES texture must not mark one pending.
        float[] matC = makeStMatrix(90, false, false);
        slot.onTextureReplaced(matC, 300L);
        checkEq(0, slot.isPending() ? 1 : 0, "shutter with no pending preview");
        checkEq(0, slot.consume(out) ? 1 : 0, "consume empty pending preview");

        // Normal stash and consume returns frame B's metadata and clears pending state.
        float[] matB = makeStMatrix(0, false, false);
        slot.stash(matB, 200L);
        checkEq(1, slot.isPending() ? 1 : 0, "stashed frame B pending");
        checkEq(1, slot.consume(out) ? 1 : 0, "consume frame B");
        checkEq(200, (int) slot.timestampNs(), "frame B timestamp");
        checkNear(matB[0], out[0], "frame B m[0]");
        checkNear(matB[5], out[5], "frame B m[5]");
        checkEq(0, slot.isPending() ? 1 : 0, "cleared after consume");

        // Pending preview B followed by shutter capture C before sender finishes: drained preview
        // renders the updated OES texture (C), so metadata must also be C's.
        slot.stash(matB, 200L);
        slot.onTextureReplaced(matC, 300L);
        checkEq(1, slot.isPending() ? 1 : 0, "still pending after shutter C");
        checkEq(1, slot.consume(out) ? 1 : 0, "consume after shutter C");
        checkEq(300, (int) slot.timestampNs(), "updated timestamp matches texture C");
        checkNear(matC[1], out[1], "updated m[1] matches texture C");
        checkNear(matC[4], out[4], "updated m[4] matches texture C");

        // clear() drops pending state and resets timestamp.
        slot.stash(matB, 400L);
        slot.clear();
        checkEq(0, slot.isPending() ? 1 : 0, "cleared pending state");
        checkEq(0, (int) slot.timestampNs(), "cleared timestamp");
        checkEq(0, slot.consume(out) ? 1 : 0, "consume after clear");
    }

    public static void main(String[] args) {
        testNormalizeRotation();
        testDetectStMatrixRotationAndMirror();
        testAsymmetricDihedralCompensation();
        testAspectAndRotationCompensation();
        testGlOutputSizeAnd16x9Framing();
        testBt601VideoRange420v();
        testPendingPreviewMetadataAcrossShutterCapture();
        if (failures != 0) {
            System.err.println(failures + " CameraGlTransformTest failure(s)");
            System.exit(1);
        }
        System.out.println("CameraGlTransformTest: ok");
    }
}
