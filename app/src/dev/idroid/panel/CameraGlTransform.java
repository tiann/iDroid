// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * Pure-Java rotation, mirror-compensation, aspect-ratio, and BT.601 video-range math for the
 * SurfaceTexture OES-to-NV12 pipeline.
 */
final class CameraGlTransform {
    static final int UNIFIED_WIDTH = 1280;
    static final int UNIFIED_HEIGHT = 960;

    private CameraGlTransform() { }

    static int normalizeRotation(int degrees) {
        int r = ((degrees % 360) + 360) % 360;
        if (r == 90 || r == 180 || r == 270) return r;
        return 0;
    }

    /**
     * Detects the clockwise rotation already baked into a SurfaceTexture 4x4 column-major transform
     * matrix {@code m} after accounting for the standard top-down GL flip ({@code uv.y -> 1 - uv.y}).
     */
    static int detectStMatrixRotationCw(float[] m) {
        if (m == null || m.length < 16) return 0;
        if (Math.abs(m[1]) > Math.abs(m[0])) {
            return (-m[4] >= 0f) ? 90 : 270;
        }
        return (-m[5] >= 0f) ? 0 : 180;
    }

    /**
     * Returns {@code true} if the top-down SurfaceTexture transform matrix {@code m} includes an odd
     * reflection (producer mirroring, negative determinant of the 2x2 Jacobian
     * {@code J = [[m0, -m4], [m1, -m5]]}).
     */
    static boolean detectStMatrixMirrored(float[] m) {
        if (m == null || m.length < 16) return false;
        float det = m[1] * m[4] - m[0] * m[5];
        return det < 0f;
    }

    static int computeShaderRotation(int desiredRawRotDeg, float[] stMatrix) {
        return normalizeRotation(desiredRawRotDeg - detectStMatrixRotationCw(stMatrix));
    }

    /**
     * Computes a column-major 2x2 sampling matrix {@code A = J^T * T} (for GLSL
     * {@code uniform mat2 uSampleMat}) such that the SurfaceTexture Jacobian
     * {@code J = [[m0, -m4], [m1, -m5]]} composed with {@code A} yields the exact unmirrored
     * inverse clockwise rotation {@code T(desiredRawRotDeg)}, cancelling both producer-baked
     * rotation and any producer mirroring.
     */
    static float[] computeOesSampleMatrix(int desiredRawRotDeg, float[] stMatrix) {
        float j00, j01, j10, j11;
        if (stMatrix == null || stMatrix.length < 16) {
            j00 = 1f;
            j01 = 0f;
            j10 = 0f;
            j11 = 1f;
        } else if (Math.abs(stMatrix[1]) > Math.abs(stMatrix[0])) {
            j00 = 0f;
            j10 = stMatrix[1] >= 0f ? 1f : -1f;
            j01 = -stMatrix[4] >= 0f ? 1f : -1f;
            j11 = 0f;
        } else {
            j00 = stMatrix[0] >= 0f ? 1f : -1f;
            j10 = 0f;
            j01 = 0f;
            j11 = -stMatrix[5] >= 0f ? 1f : -1f;
        }

        float t00, t01, t10, t11;
        switch (normalizeRotation(desiredRawRotDeg)) {
            case 90:
                t00 = 0f;  t01 = 1f;
                t10 = -1f; t11 = 0f;
                break;
            case 180:
                t00 = -1f; t01 = 0f;
                t10 = 0f;  t11 = -1f;
                break;
            case 270:
                t00 = 0f;  t01 = -1f;
                t10 = 1f;  t11 = 0f;
                break;
            default:
                t00 = 1f;  t01 = 0f;
                t10 = 0f;  t11 = 1f;
                break;
        }

        float a00 = j00 * t00 + j10 * t10;
        float a01 = j00 * t01 + j10 * t11;
        float a10 = j01 * t00 + j11 * t10;
        float a11 = j01 * t01 + j11 * t11;
        return new float[]{a00, a10, a01, a11};
    }

    /**
     * Computes even, 4-pixel-width-aligned NV12 output dimensions fitting within
     * {@code UNIFIED_WIDTH x UNIFIED_HEIGHT} while preserving the rotated source aspect ratio so
     * 16:9 streams are not cropped twice (once in GL to 4:3 and again in the guest for 16:9 video).
     */
    static int[] computeGlOutputSize(int rawSrcW, int rawSrcH, int desiredRawRotDeg) {
        if (rawSrcW <= 0 || rawSrcH <= 0) {
            return new int[]{UNIFIED_WIDTH, UNIFIED_HEIGHT};
        }
        int rot = normalizeRotation(desiredRawRotDeg);
        float effW = (rot == 90 || rot == 270) ? rawSrcH : rawSrcW;
        float effH = (rot == 90 || rot == 270) ? rawSrcW : rawSrcH;
        float srcAspect = effW / effH;
        float boxAspect = (float) UNIFIED_WIDTH / (float) UNIFIED_HEIGHT;
        if (Math.abs(srcAspect - boxAspect) < 1e-4f) {
            return new int[]{UNIFIED_WIDTH, UNIFIED_HEIGHT};
        }
        int outW;
        int outH;
        if (srcAspect > boxAspect) {
            outW = UNIFIED_WIDTH;
            outH = Math.round(UNIFIED_WIDTH / srcAspect);
        } else {
            outH = UNIFIED_HEIGHT;
            outW = Math.round(UNIFIED_HEIGHT * srcAspect);
        }
        outW = Math.max(4, (outW + 2) & ~3);
        outH = Math.max(2, (outH + 1) & ~1);
        if (outW > UNIFIED_WIDTH) outW = UNIFIED_WIDTH;
        if (outH > UNIFIED_HEIGHT) outH = UNIFIED_HEIGHT;
        return new int[]{outW, outH};
    }

    /**
     * Computes center-crop UV scale factors {@code (scaleX, scaleY)} applied in output normalized
     * space before {@link #computeOesSampleMatrix} so the raw stream {@code (rawSrcW x rawSrcH)} maps
     * onto {@code (outW x outH)} without aspect-ratio distortion.
     */
    static float[] computeOesAspectScale(
            int rawSrcW, int rawSrcH, int outW, int outH, int desiredRawRotDeg, float[] stMatrix) {
        if (rawSrcW <= 0 || rawSrcH <= 0 || outW <= 0 || outH <= 0) {
            return new float[]{1f, 1f};
        }
        int rot = normalizeRotation(desiredRawRotDeg);
        float effW = (rot == 90 || rot == 270) ? rawSrcH : rawSrcW;
        float effH = (rot == 90 || rot == 270) ? rawSrcW : rawSrcH;
        float srcAspect = effW / effH;
        float outAspect = (float) outW / (float) outH;
        if (Math.abs(srcAspect - outAspect) < 1e-4f) {
            return new float[]{1f, 1f};
        }
        if (srcAspect > outAspect) {
            return new float[]{outAspect / srcAspect, 1f};
        }
        return new float[]{1f, srcAspect / outAspect};
    }

    static int rgbToVideoY(float r, float g, float b) {
        float y = (0.299f * r + 0.587f * g + 0.114f * b) * (219f / 255f) + (16f / 255f);
        return Math.round(Math.max(16f / 255f, Math.min(235f / 255f, y)) * 255f);
    }

    static int rgbToVideoU(float r, float g, float b) {
        float u = (-0.168736f * r - 0.331264f * g + 0.5f * b) * (224f / 255f) + (128f / 255f);
        return Math.round(Math.max(16f / 255f, Math.min(240f / 255f, u)) * 255f);
    }

    static int rgbToVideoV(float r, float g, float b) {
        float v = (0.5f * r - 0.418688f * g - 0.081312f * b) * (224f / 255f) + (128f / 255f);
        return Math.round(Math.max(16f / 255f, Math.min(240f / 255f, v)) * 255f);
    }

    /**
     * Tracks the single replaceable pending preview metadata slot while the GL socket sender is
     * busy, keeping the transform matrix and timestamp aligned with the current OES texture if a
     * shutter capture replaces that texture before the sender drains.
     */
    static final class PendingPreview {
        private boolean pending;
        private long timestampNs;
        private final float[] stMatrix = new float[16];

        void stash(float[] matrix, long tsNs) {
            if (matrix != null && matrix.length >= 16) {
                System.arraycopy(matrix, 0, stMatrix, 0, 16);
            }
            timestampNs = tsNs;
            pending = true;
        }

        void onTextureReplaced(float[] matrix, long tsNs) {
            if (!pending) return;
            stash(matrix, tsNs);
        }

        boolean consume(float[] outMatrix) {
            if (!pending) return false;
            pending = false;
            if (outMatrix != null && outMatrix.length >= 16) {
                System.arraycopy(stMatrix, 0, outMatrix, 0, 16);
            }
            return true;
        }

        long timestampNs() {
            return timestampNs;
        }

        boolean isPending() {
            return pending;
        }

        void clear() {
            pending = false;
            timestampNs = 0L;
        }
    }
}
