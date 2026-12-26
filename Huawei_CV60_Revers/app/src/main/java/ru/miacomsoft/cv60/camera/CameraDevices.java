package ru.miacomsoft.cv60.camera;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;

/**
 * USB camera discovery shared by the activity and the foreground service.
 *
 * <p>Only one camera is used at a time.  The HUAWEI CV60 has priority if both
 * camera types are present; in the normal hot-swap workflow only one of them
 * is plugged in at a time.</p>
 */
public final class CameraDevices {
    public enum Kind {
        HUAWEI_CV60,
        VPAI_WS
    }

    public static final int HUAWEI_VENDOR_ID = 0x12D1;
    public static final int HUAWEI_PRODUCT_ID = 0x109B;

    // VIA VPai "Vpai gadget": TCP2USB (WebSocket control/media over USB).
    public static final int VIA_VENDOR_ID = 0x0525;
    public static final int VIA_TCP2USB_PRODUCT_ID = 0xA4A0;

    // These two VIA modes are known from the decompiled app and are reserved
    // for future protocol implementations.  They are deliberately not treated
    // as supported until a matching camera implementation exists.
    public static final int VIA_VTP_PRODUCT_ID = 0xA4A1;
    public static final int VIA_UVC_PRODUCT_ID = 0x300A;
    public static final int VIA_UVC_VENDOR_ID = 0x040D;

    private CameraDevices() {
    }

    public static Kind kindOf(UsbDevice device) {
        if (device == null) {
            return null;
        }
        int vendor = device.getVendorId();
        int product = device.getProductId();
        if (vendor == HUAWEI_VENDOR_ID && product == HUAWEI_PRODUCT_ID) {
            return Kind.HUAWEI_CV60;
        }
        if (vendor == VIA_VENDOR_ID && product == VIA_TCP2USB_PRODUCT_ID) {
            return Kind.VPAI_WS;
        }
        return null;
    }

    public static boolean isSupported(UsbDevice device) {
        return kindOf(device) != null;
    }

    public static UsbDevice findCamera(UsbManager manager) {
        if (manager == null) {
            return null;
        }
        UsbDevice vpai = null;
        for (UsbDevice device : manager.getDeviceList().values()) {
            Kind kind = kindOf(device);
            if (kind == Kind.HUAWEI_CV60) {
                return device;
            }
            if (kind == Kind.VPAI_WS && vpai == null) {
                vpai = device;
            }
        }
        return vpai;
    }

    public static boolean isSame(UsbDevice first, UsbDevice second) {
        if (first == null || second == null) {
            return false;
        }
        return first.getDeviceId() == second.getDeviceId()
                && first.getVendorId() == second.getVendorId()
                && first.getProductId() == second.getProductId();
    }
}
