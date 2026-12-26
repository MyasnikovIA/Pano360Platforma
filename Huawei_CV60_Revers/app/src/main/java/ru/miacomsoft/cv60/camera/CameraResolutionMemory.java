package ru.miacomsoft.cv60.camera;

/**
 * Remembers the last actually-started stream resolution and camera type.
 *
 * <p>When a camera of another type is plugged in, CameraSession asks this
 * class for the closest available setting to the previous actual stream.
 * Unplugging/replugging the same camera type keeps the selected setting.</p>
 */
final class CameraResolutionMemory {
    private static CameraDevices.Kind lastKind;
    private static int lastWidth;
    private static int lastHeight;

    private CameraResolutionMemory() {
    }

    static synchronized int adaptLiveSetting(CameraDevices.Kind kind, int requested) {
        if (lastKind != null && lastKind != kind && lastWidth > 0 && lastHeight > 0) {
            return CameraResolution.closestLiveSetting(lastWidth, lastHeight);
        }
        return requested;
    }

    static synchronized void remember(CameraDevices.Kind kind, int width, int height) {
        if (kind == null || width <= 0 || height <= 0) {
            return;
        }
        lastKind = kind;
        lastWidth = width;
        lastHeight = height;
    }
}
