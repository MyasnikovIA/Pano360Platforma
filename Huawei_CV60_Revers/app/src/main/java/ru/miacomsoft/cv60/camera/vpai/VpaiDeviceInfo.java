package ru.miacomsoft.cv60.camera.vpai;

import org.json.JSONObject;

/**
 * Parsed {@code getdeviceinfo} response of the VIA VPai camera.
 */
public final class VpaiDeviceInfo {
    public int version;
    public String product = "";
    public String manufactory = "";
    public String module = "";
    public long sdsize;
    public int remainbattery;
    public long sdused;
    public int devicestatus;
    public int externalpower;
    public String deviceid = "";
    public String mac = "";
    public int stationenabled;
    public String devcheck = "";
    public int idletime = -1;

    public static VpaiDeviceInfo parse(String json) {
        if (json == null || json.isEmpty()) {
            return null;
        }
        try {
            JSONObject object = new JSONObject(json);
            if (object.optInt(VpaiCommands.FIELD_RET, 8) != 0) {
                return null;
            }
            VpaiDeviceInfo info = new VpaiDeviceInfo();
            info.version = object.optInt(VpaiCommands.FIELD_VERSION);
            info.product = object.optString(VpaiCommands.FIELD_PRODUCT, "");
            info.manufactory = object.optString(VpaiCommands.FIELD_MANUFACTORY, "");
            info.module = object.optString(VpaiCommands.FIELD_MODULE, "").trim();
            info.sdsize = object.optLong(VpaiCommands.FIELD_SD_SIZE);
            info.remainbattery = object.optInt(VpaiCommands.FIELD_REMAIN_BATTERY);
            info.sdused = object.optLong(VpaiCommands.FIELD_SD_USED);
            info.devicestatus = object.optInt(VpaiCommands.FIELD_DEVICE_STATUS);
            info.externalpower = object.optInt(VpaiCommands.FIELD_EXTERNAL_POWER);
            info.deviceid = object.optString(VpaiCommands.FIELD_DEVICE_ID, "");
            info.mac = object.optString(VpaiCommands.FIELD_MAC, "");
            info.stationenabled = object.optInt(VpaiCommands.FIELD_STATION_ENABLED);
            info.devcheck = object.optString(VpaiCommands.FIELD_DEVCHECK, "");
            info.idletime = object.has(VpaiCommands.FIELD_IDLE_TIME)
                    ? object.optInt(VpaiCommands.FIELD_IDLE_TIME) : -1;
            return info;
        } catch (Exception e) {
            return null;
        }
    }

    public String describe() {
        return "product=" + product + " manufactory=" + manufactory
                + " module=" + module + " version=" + version
                + " deviceid=" + deviceid;
    }
}
