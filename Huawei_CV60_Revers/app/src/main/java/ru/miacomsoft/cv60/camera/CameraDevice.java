package ru.miacomsoft.cv60.camera;

import android.hardware.usb.UsbDevice;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Common camera API used by {@link CameraSession}.
 *
 * <p>The HUAWEI CV60 and the VIA VPai camera expose completely different USB
 * protocols.  Everything above the camera implementation (local H.264 server,
 * recording, remote link, web UI, photo metadata) works with this interface,
 * so a camera can be swapped while the application stays running.</p>
 */
public interface CameraDevice {
    void open(UsbDevice device) throws CameraException;

    void close();

    boolean isLiveViewRunning();

    void setLogoType(int logoType) throws CameraException;

    void setPhotoResolution(int setting) throws CameraException;

    void setVideoResolution(int setting) throws CameraException;

    void startLiveView(int resolutionSetting) throws CameraException;

    void stopLiveView() throws CameraException;

    LiveFrame readLiveViewFrame() throws CameraException;

    void capturePhoto(OutputStream out, int orientation, int photoResolution)
            throws CameraException, IOException;

    int getLiveWidth();

    int getLiveHeight();
}
