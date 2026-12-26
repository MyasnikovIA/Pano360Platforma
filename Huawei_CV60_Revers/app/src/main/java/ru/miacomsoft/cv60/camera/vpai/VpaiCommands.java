package ru.miacomsoft.cv60.camera.vpai;

/**
 * Commands recovered from the decompiled VIA VPai Android application
 * (com.via.vpai, 2020-07-07).
 *
 * <p>The USB VPai gadget with id {@code 0525:a4a0} exposes a TCP2USB bridge.
 * The control WebSocket ({@code /req} on camera port 8721) uses an
 * {@code action} JSON field, while the media WebSocket
 * ({@code /Vpaimedia} on camera port 8720) uses a {@code cmd} JSON field.
 * Both add a numeric {@code cookie}; control replies are matched by cookie and
 * media replies by {@code cmd}.</p>
 */
public final class VpaiCommands {
    private VpaiCommands() {
    }

    // ------------------------------------------------------------------
    // Control WebSocket actions (CtrlPortConn)
    // ------------------------------------------------------------------
    public static final String CTRL_GET_DEVICE_INFO = "getdeviceinfo";
    public static final String CTRL_SYNC_TIME = "synctime";
    public static final String CTRL_GET_FILE_LIST = "filelist";
    public static final String CTRL_DELETE_FILES = "deletefiles";
    public static final String CTRL_SET_LANGUAGE = "setlanguage";
    public static final String CTRL_SET_WIFI_AP_INFO = "setwifiapinfo";
    public static final String CTRL_SET_WIFI_STATION_INFO = "setwifistationinfo";
    public static final String CTRL_FORGET_NETWORK = "forgetnetwork";
    public static final String CTRL_GET_WIFI_LIST = "getwifilist";
    public static final String CTRL_ENABLE_INTERNET = "enableinternet";
    public static final String CTRL_UPGRADE_DEVICE = "updatedevice";
    public static final String CTRL_SET_WIFI_SCAN_INTERVAL = "setwifiscaninterval";
    public static final String CTRL_RESTART_DEVICE = "restartdevice";
    public static final String CTRL_START_RECORD = "startRec";
    public static final String CTRL_STOP_RECORD = "stopRec";
    public static final String CTRL_SET_CONFIG = "setconfig";

    // ------------------------------------------------------------------
    // Media WebSocket commands (MediaPortConn)
    // ------------------------------------------------------------------
    public static final String MEDIA_START_RECORD = "startRec";
    public static final String MEDIA_STOP_RECORD = "stopRec";
    public static final String MEDIA_TOGGLE_RECORD = "toggleRec";
    public static final String MEDIA_START_PREVIEW = "startPrv";
    public static final String MEDIA_STOP_PREVIEW = "stopPrv";
    public static final String MEDIA_TAKE_PICTURE = "takePic";
    public static final String MEDIA_TAKING_PICTURE = "takingPic";
    public static final String MEDIA_SEEK = "seek";
    public static final String MEDIA_VIDEO_INFO = "videoInfo";
    public static final String MEDIA_AUDIO_ON = "audio";
    public static final String MEDIA_SET_RESOLUTION = "setResolution";
    public static final String MEDIA_SET_VIDEO_CONFIG = "setVideoConfig";
    public static final String MEDIA_START_LIVESTREAM = "startLivestream";
    public static final String MEDIA_STOP_LIVESTREAM = "stopLivestream";
    public static final String MEDIA_GET_LIVESTREAM_STATUS = "getLivestreamStatus";
    public static final String MEDIA_LIVESTREAM_STATUS = "livestreamstatus";
    public static final String MEDIA_SET_LOCATION = "setLocation";
    public static final String MEDIA_TOAST_COMMAND = "toastcommand";

    // JSON fields used by the decompiled protocol.
    public static final String FIELD_ACTION = "action";
    public static final String FIELD_CMD = "cmd";
    public static final String FIELD_COOKIE = "cookie";
    public static final String FIELD_RET = "ret";
    public static final String FIELD_RANDOM = "random";
    public static final String FIELD_DATE = "date";
    public static final String FIELD_TIME = "time";
    public static final String FIELD_TIMEZONE = "timezone";
    public static final String FIELD_WIDTH = "width";
    public static final String FIELD_HEIGHT = "height";
    public static final String FIELD_FILENAME = "filename";
    public static final String FIELD_FLAG = "flag";
    public static final String FIELD_LOCATION_LATITUDE = "latitude";
    public static final String FIELD_LOCATION_LONGITUDE = "longitude";
    public static final String FIELD_STREAM_URL = "streamurl";
    public static final String FIELD_STREAM_ID = "streamid";
    public static final String FIELD_TITLE = "title";
    public static final String FIELD_VIDEO_BPS = "vbps";
    public static final String FIELD_AUDIO = "audio";
    public static final String FIELD_NETWORK_STATUS = "status";
    public static final String FIELD_LANGUAGE = "language";
    public static final String FIELD_PASSWORD = "password";
    public static final String FIELD_SSID = "ssid";
    public static final String FIELD_SECURITY = "security";
    public static final String FIELD_INTERVAL = "interval";
    public static final String FIELD_FILESIZE = "filesize";
    public static final String FIELD_IDLE_TIME = "idletime";
    public static final String FIELD_LIST = "list";
    public static final String FIELD_DEVICE_ID = "deviceid";

    // DeviceInfo fields returned by getdeviceinfo.
    public static final String FIELD_VERSION = "version";
    public static final String FIELD_PRODUCT = "product";
    public static final String FIELD_MANUFACTORY = "manufactory";
    public static final String FIELD_MODULE = "module";
    public static final String FIELD_SD_SIZE = "sdsize";
    public static final String FIELD_REMAIN_BATTERY = "remainbattery";
    public static final String FIELD_SD_USED = "sdused";
    public static final String FIELD_DEVICE_STATUS = "devicestatus";
    public static final String FIELD_EXTERNAL_POWER = "externalpower";
    public static final String FIELD_MAC = "mac";
    public static final String FIELD_STATION_ENABLED = "stationenabled";
    public static final String FIELD_DEVCHECK = "devcheck";

    public static final String CONTROL_PATH = "/req";
    public static final String MEDIA_PATH = "/Vpaimedia";
    public static final int CONTROL_PORT = 8721;
    public static final int MEDIA_PORT = 8720;

    /**
     * Complete action list of the control WebSocket recovered from
     * CtrlPortConn.  Each is sent as {"action": ..., "cookie": ...}.
     */
    public static final String[] CONTROL_ACTIONS = {
            CTRL_GET_DEVICE_INFO, CTRL_SYNC_TIME, CTRL_GET_FILE_LIST,
            CTRL_DELETE_FILES, CTRL_SET_LANGUAGE, CTRL_SET_WIFI_AP_INFO,
            CTRL_SET_WIFI_STATION_INFO, CTRL_FORGET_NETWORK, CTRL_GET_WIFI_LIST,
            CTRL_ENABLE_INTERNET, CTRL_UPGRADE_DEVICE,
            CTRL_SET_WIFI_SCAN_INTERVAL, CTRL_RESTART_DEVICE,
            CTRL_START_RECORD, CTRL_STOP_RECORD, CTRL_SET_CONFIG
    };

    /**
     * Complete command list of the media WebSocket recovered from
     * MediaPortConn.  Each is sent as {"cmd": ..., "cookie": ...}.
     */
    public static final String[] MEDIA_COMMANDS = {
            MEDIA_START_RECORD, MEDIA_STOP_RECORD, MEDIA_TOGGLE_RECORD,
            MEDIA_START_PREVIEW, MEDIA_STOP_PREVIEW, MEDIA_TAKE_PICTURE,
            MEDIA_SEEK, MEDIA_VIDEO_INFO, MEDIA_AUDIO_ON, MEDIA_SET_RESOLUTION,
            MEDIA_SET_VIDEO_CONFIG, MEDIA_START_LIVESTREAM,
            MEDIA_STOP_LIVESTREAM, MEDIA_GET_LIVESTREAM_STATUS,
            MEDIA_SET_LOCATION
    };

    /**
     * VTP mode (USB 0525:a4a1) command opcodes found in the decompiled
     * VTPProxy/VPaiVTPDevice code.  VTP uses a different binary packet
     * protocol; these constants document that protocol.  The currently
     * implemented VPai mode is the TCP2USB WebSocket mode (0525:a4a0).
     */
    public static final int VTP_CMD_GET_DEVICE_INFO = 1;
    public static final int VTP_CMD_GET_UBOOT_ENV = 112;
    public static final int VTP_CMD_START_PREVIEW = 33;
    public static final int VTP_CMD_STOP_PREVIEW = 36;
    public static final int VTP_CMD_TAKE_PICTURE = 34;
    public static final int VTP_CMD_SET_RESOLUTION = 54;
    public static final int VTP_CMD_GET_VIDEO_INFO = 48;
    public static final int VTP_CMD_UPDATE = 16;
    public static final int VTP_CMD_UPDATE_REPLY = 17;
    public static final int VTP_CMD_UPDATE_DATA = 18;
    public static final int VTP_CMD_SUSPEND = 114;
    public static final int VTP_CMD_RESUME = 115;
}
