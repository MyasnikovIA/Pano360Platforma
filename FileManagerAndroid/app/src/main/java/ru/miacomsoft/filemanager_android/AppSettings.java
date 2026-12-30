package ru.miacomsoft.filemanager_android;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.UUID;

/**
 * Persistent settings of the file-manager Android agent.
 *
 * <p>The application connects only to the server that is stored here.  The
 * stream/video port is used only for registering the device in the server's
 * device list and for keeping it online; no camera is involved.  File
 * operations use the HTTP command API on {@link #commandBaseUrl}.</p>
 */
public final class AppSettings {
    public static final String PREFS = "filemanager_settings";
    public static final String KEY_DEVICE_NAME = "device_name";
    public static final String KEY_AUTOSTART = "autostart";
    public static final String KEY_FILE_SERVICE = "file_service_enabled";
    public static final String KEY_SCRCPY_ENABLED = "scrcpy_enabled";
    public static final String KEY_SERVER_HOST = "server_host";
    public static final String KEY_CONTROL_PORT = "control_port";
    public static final String KEY_VIDEO_PORT = "video_port";
    public static final String KEY_DEVICE_PASSWORD = "device_password";
    public static final String KEY_DEVICE_PASSWORD_SET = "device_password_set";
    public static final String KEY_DEVICE_TOKEN = "device_token";
    public static final String KEY_SCRCPY_LOCAL_ADBD_PORT = "scrcpy_local_adbd_port";
    public static final String KEY_SCRCPY_AUTO_APPROVE = "scrcpy_auto_approve";

    public static final int DEFAULT_CONTROL_PORT = 8000;
    public static final int DEFAULT_VIDEO_PORT = 9000;
    public static final int DEFAULT_LOCAL_ADBD_PORT = 5555;

    public final String deviceName;
    public final boolean autostart;
    public final boolean fileServiceEnabled;
    public final boolean scrcpyEnabled;
    /** Host/IP of the only server this application is allowed to connect to. */
    public final String serverHost;
    public final int controlPort;
    /** Port used by ServerHuawei360's video/stream listener for device presence. */
    public final int videoPort;
    /** http://host:controlPort */
    public final String commandBaseUrl;
    public final String devicePassword;
    public final String deviceToken;
    public final int scrcpyLocalAdbdPort;
    public final boolean scrcpyAutoApprove;

    private AppSettings(String deviceName, boolean autostart, boolean fileServiceEnabled,
                        boolean scrcpyEnabled, String serverHost, int controlPort,
                        int videoPort, String devicePassword, String deviceToken,
                        int scrcpyLocalAdbdPort, boolean scrcpyAutoApprove) {
        this.deviceName = deviceName;
        this.autostart = autostart;
        this.fileServiceEnabled = fileServiceEnabled;
        this.scrcpyEnabled = scrcpyEnabled;
        this.serverHost = serverHost;
        this.controlPort = controlPort;
        this.videoPort = videoPort;
        this.commandBaseUrl = serverHost.isEmpty() || controlPort <= 0
                ? "" : "http://" + serverHost + ":" + controlPort;
        this.devicePassword = devicePassword;
        this.deviceToken = deviceToken;
        this.scrcpyLocalAdbdPort = scrcpyLocalAdbdPort;
        this.scrcpyAutoApprove = scrcpyAutoApprove;
    }

    public static AppSettings load(Context context) {
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String token = prefs.getString(KEY_DEVICE_TOKEN, "");
        if (token.isEmpty()) {
            token = UUID.randomUUID().toString().replace("-", "");
            prefs.edit().putString(KEY_DEVICE_TOKEN, token).apply();
        }
        String password = prefs.getString(KEY_DEVICE_PASSWORD, "");
        boolean passwordSet = prefs.getBoolean(KEY_DEVICE_PASSWORD_SET, false);
        if (!passwordSet) {
            if (password.isEmpty()) {
                password = generatePassword();
            }
            prefs.edit()
                    .putString(KEY_DEVICE_PASSWORD, password)
                    .putBoolean(KEY_DEVICE_PASSWORD_SET, true)
                    .apply();
        }
        String host = prefs.getString(KEY_SERVER_HOST, "").trim();
        return new AppSettings(
                prefs.getString(KEY_DEVICE_NAME, defaultDeviceName(context)),
                prefs.getBoolean(KEY_AUTOSTART, true),
                prefs.getBoolean(KEY_FILE_SERVICE, true),
                prefs.getBoolean(KEY_SCRCPY_ENABLED, true),
                host,
                prefs.getInt(KEY_CONTROL_PORT, DEFAULT_CONTROL_PORT),
                prefs.getInt(KEY_VIDEO_PORT, DEFAULT_VIDEO_PORT),
                password,
                token,
                prefs.getInt(KEY_SCRCPY_LOCAL_ADBD_PORT, DEFAULT_LOCAL_ADBD_PORT),
                prefs.getBoolean(KEY_SCRCPY_AUTO_APPROVE, true));
    }

    public boolean isFileServiceConfigured() {
        return !serverHost.isEmpty() && controlPort > 0 && videoPort > 0
                && deviceName != null && !deviceName.trim().isEmpty();
    }

    public boolean isScrcpyConfigured() {
        return !serverHost.isEmpty() && controlPort > 0
                && deviceName != null && !deviceName.trim().isEmpty()
                && scrcpyLocalAdbdPort > 0;
    }

    public static String generatePassword() {
        final String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
        SecureRandom random = new SecureRandom();
        StringBuilder result = new StringBuilder(10);
        for (int i = 0; i < 10; i++) {
            result.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return result.toString();
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest((value == null ? "" : value)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                result.append(Character.forDigit((b >>> 4) & 0xF, 16));
                result.append(Character.forDigit(b & 0xF, 16));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String defaultDeviceName(Context context) {
        String model = Build.MODEL == null ? "device" : Build.MODEL;
        model = model.replaceAll("[^A-Za-z0-9_-]", "_");
        String id = Settings.Secure.getString(context.getContentResolver(),
                Settings.Secure.ANDROID_ID);
        if (id == null || id.isEmpty()) {
            id = "0000";
        }
        String suffix = id.length() > 4 ? id.substring(id.length() - 4) : id;
        return ("FM-" + model + "-" + suffix).toUpperCase(Locale.US);
    }

    /**
     * Accepts a plain host/IP or an http(s) URL and returns a bare host name.
     * Keeping a single normalized field prevents accidentally connecting to a
     * second, unconfigured server.
     */
    public static String normalizeHost(String value) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) {
            return "";
        }
        try {
            if (text.contains("://")) {
                java.net.URI uri = java.net.URI.create(text);
                if (uri.getHost() != null) {
                    return uri.getHost();
                }
            }
        } catch (Exception ignored) {
        }
        int slash = text.indexOf('/');
        if (slash >= 0) {
            text = text.substring(0, slash);
        }
        int firstColon = text.indexOf(':');
        int lastColon = text.lastIndexOf(':');
        if (firstColon > 0 && firstColon == lastColon) {
            String port = text.substring(firstColon + 1);
            if (!port.isEmpty() && port.matches("[0-9]+")) {
                text = text.substring(0, firstColon);
            }
        }
        return text.trim();
    }
}
